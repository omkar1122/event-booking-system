package com.eventbooking.service;

import com.eventbooking.api.dto.BookingDtos.PageResponse;
import com.eventbooking.api.dto.EventDtos.*;
import com.eventbooking.domain.entity.*;
import com.eventbooking.domain.repository.BookingRepository;
import com.eventbooking.domain.repository.EventRepository;
import com.eventbooking.domain.repository.UserRepository;
import com.eventbooking.exception.ApiException;
import com.eventbooking.jobs.JobEnqueueService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class EventService {

    private final EventRepository eventRepository;
    private final UserRepository userRepository;
    private final BookingRepository bookingRepository;
    private final JobEnqueueService jobEnqueueService;

    @Transactional
    public EventResponse createEvent(UUID organizerId, CreateEventRequest req) {
        if (!req.endTime().isAfter(req.startTime())) {
            throw ApiException.badRequest("INVALID_TIME_RANGE", "endTime must be after startTime");
        }
        User organizer = userRepository.findById(organizerId)
                .orElseThrow(() -> ApiException.notFound("Organizer not found"));

        Event event = Event.builder()
                .organizer(organizer)
                .title(req.title().trim())
                .description(req.description().trim())
                .venue(req.venue().trim())
                .startTime(req.startTime())
                .endTime(req.endTime())
                .priceCents(req.priceCents())
                .totalSeats(req.totalSeats())
                .availableSeats(req.totalSeats())
                .status(EventStatus.PUBLISHED)
                .updateSequence(0)
                .build();

        return toResponse(eventRepository.save(event));
    }

    @Transactional(readOnly = true)
    public PageResponse<EventResponse> browseEvents(
            String query,
            String venue,
            Instant fromTime,
            Instant toTime,
            boolean availableOnly,
            boolean includeCancelled,
            Pageable pageable
    ) {
        EventStatus statusFilter = includeCancelled ? null : EventStatus.PUBLISHED;
        String cleanQuery = (query == null || query.isBlank()) ? null : query.trim();
        String cleanVenue = (venue == null || venue.isBlank()) ? null : venue.trim();

        Page<EventResponse> page = eventRepository
                .searchEvents(statusFilter, cleanQuery, cleanVenue, fromTime, toTime, availableOnly, pageable)
                .map(EventService::toResponse);

        return toPageResponse(page);
    }

    @Transactional(readOnly = true)
    public EventResponse getEvent(UUID eventId) {
        Event event = eventRepository.findById(eventId)
                .orElseThrow(() -> ApiException.notFound("Event not found"));
        return toResponse(event);
    }

    @Transactional(readOnly = true)
    public PageResponse<EventResponse> getOrganizerEvents(UUID organizerId, Pageable pageable) {
        Page<EventResponse> page = eventRepository
                .findByOrganizerIdOrderByStartTimeAsc(organizerId, pageable)
                .map(EventService::toResponse);
        return toPageResponse(page);
    }

    @Transactional
    public EventUpdateResponse updateEvent(UUID eventId, UUID organizerId, UpdateEventRequest req) {
        Event event = loadOwnedEvent(eventId, organizerId);
        if (event.getStatus() == EventStatus.CANCELLED) {
            throw ApiException.conflict("EVENT_CANCELLED", "Cannot update a cancelled event");
        }

        List<String> changes = new ArrayList<>();

        if (req.title() != null) {
            String next = req.title().trim();
            if (!next.equals(event.getTitle())) {
                changes.add("Title changed from \"" + event.getTitle() + "\" to \"" + next + "\"");
                event.setTitle(next);
            }
        }
        if (req.description() != null) {
            String next = req.description().trim();
            if (!next.equals(event.getDescription())) {
                changes.add("Event description was updated");
                event.setDescription(next);
            }
        }
        if (req.venue() != null) {
            String next = req.venue().trim();
            if (!next.equals(event.getVenue())) {
                changes.add("Venue changed from \"" + event.getVenue() + "\" to \"" + next + "\"");
                event.setVenue(next);
            }
        }
        Instant nextStart = req.startTime() != null ? req.startTime() : event.getStartTime();
        Instant nextEnd = req.endTime() != null ? req.endTime() : event.getEndTime();
        if (!nextEnd.isAfter(nextStart)) {
            throw ApiException.badRequest("INVALID_TIME_RANGE", "endTime must be after startTime");
        }
        if (!Objects.equals(nextStart, event.getStartTime())) {
            changes.add("Start time changed from " + event.getStartTime() + " to " + nextStart);
            event.setStartTime(nextStart);
        }
        if (!Objects.equals(nextEnd, event.getEndTime())) {
            changes.add("End time changed from " + event.getEndTime() + " to " + nextEnd);
            event.setEndTime(nextEnd);
        }
        if (req.priceCents() != null && req.priceCents() != event.getPriceCents()) {
            changes.add("Ticket price changed from " + formatMoney(event.getPriceCents()) + " to " + formatMoney(req.priceCents()));
            event.setPriceCents(req.priceCents());
        }
        if (req.totalSeats() != null && req.totalSeats() != event.getTotalSeats()) {
            int bookedSeats = bookingRepository.sumSeatsByEventIdAndStatus(event.getId(), BookingStatus.CONFIRMED);
            if (req.totalSeats() < bookedSeats) {
                throw ApiException.conflict(
                        "CAPACITY_BELOW_BOOKED",
                        "Cannot reduce totalSeats to " + req.totalSeats() + "; " + bookedSeats + " seats are already booked"
                );
            }
            int delta = req.totalSeats() - event.getTotalSeats();
            int nextAvailable = Math.max(0, event.getAvailableSeats() + delta);
            changes.add("Total capacity changed from " + event.getTotalSeats() + " to " + req.totalSeats());
            event.setTotalSeats(req.totalSeats());
            event.setAvailableSeats(Math.min(req.totalSeats(), nextAvailable));
        }

        int notificationsQueued = 0;
        if (!changes.isEmpty()) {
            event.setUpdateSequence(event.getUpdateSequence() + 1);
            event = eventRepository.save(event);

            List<User> bookedCustomers = bookingRepository.findDistinctCustomersByEventIdAndStatus(
                    event.getId(), BookingStatus.CONFIRMED);
            notificationsQueued = jobEnqueueService.enqueueEventUpdateNotifications(event, bookedCustomers, changes);
        }

        return new EventUpdateResponse(toResponse(event), changes, notificationsQueued);
    }

    @Transactional
    public EventUpdateResponse cancelEvent(UUID eventId, UUID organizerId) {
        Event event = loadOwnedEvent(eventId, organizerId);
        if (event.getStatus() == EventStatus.CANCELLED) {
            return new EventUpdateResponse(toResponse(event), List.of(), 0);
        }

        event.setStatus(EventStatus.CANCELLED);
        event.setUpdateSequence(event.getUpdateSequence() + 1);
        event = eventRepository.save(event);

        List<String> changes = List.of("Event status changed from PUBLISHED to CANCELLED");
        List<User> bookedCustomers = bookingRepository.findDistinctCustomersByEventIdAndStatus(
                event.getId(), BookingStatus.CONFIRMED);
        int notificationsQueued = jobEnqueueService.enqueueEventUpdateNotifications(event, bookedCustomers, changes);

        return new EventUpdateResponse(toResponse(event), changes, notificationsQueued);
    }

    @Transactional(readOnly = true)
    public Event loadOwnedEvent(UUID eventId, UUID organizerId) {
        Event event = eventRepository.findById(eventId)
                .orElseThrow(() -> ApiException.notFound("Event not found"));
        if (!event.getOrganizer().getId().equals(organizerId)) {
            throw ApiException.forbidden("You can only manage events that you created");
        }
        return event;
    }

    public static EventResponse toResponse(Event event) {
        return new EventResponse(
                event.getId(),
                event.getOrganizer().getId(),
                event.getOrganizer().getName(),
                event.getTitle(),
                event.getDescription(),
                event.getVenue(),
                event.getStartTime(),
                event.getEndTime(),
                event.getPriceCents(),
                event.getTotalSeats(),
                event.getAvailableSeats(),
                event.getStatus(),
                event.getUpdateSequence(),
                event.getCreatedAt(),
                event.getUpdatedAt()
        );
    }

    public static String formatMoney(long cents) {
        return String.format("$%.2f", cents / 100.0);
    }

    public static <T> PageResponse<T> toPageResponse(Page<T> page) {
        return new PageResponse<>(
                page.getContent(),
                page.getNumber(),
                page.getSize(),
                page.getTotalElements(),
                page.getTotalPages()
        );
    }
}
