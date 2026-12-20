package com.eventbooking.service;

import com.eventbooking.api.dto.BookingDtos.*;
import com.eventbooking.domain.entity.*;
import com.eventbooking.domain.repository.BookingRepository;
import com.eventbooking.domain.repository.EmailDeliveryLogRepository;
import com.eventbooking.domain.repository.EventRepository;
import com.eventbooking.domain.repository.UserRepository;
import com.eventbooking.exception.ApiException;
import com.eventbooking.jobs.JobEnqueueService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class BookingService {

    private static final String REF_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final BookingRepository bookingRepository;
    private final EventRepository eventRepository;
    private final UserRepository userRepository;
    private final EmailDeliveryLogRepository deliveryLogRepository;
    private final JobEnqueueService jobEnqueueService;
    private final EventService eventService;

    /**
     * Books tickets atomically with zero overselling guarantee.
     * Step 1: Return existing booking if idempotencyKey matches.
     * Step 2: Atomic SQL UPDATE events SET available_seats = available_seats - seats
     *         WHERE id = ? AND status = 'PUBLISHED' AND available_seats >= seats.
     * Step 3: Insert Booking + BackgroundJob (transactional outbox) in the SAME transaction.
     */
    @Transactional
    public BookingResponse createBooking(UUID eventId, UUID customerId, CreateBookingRequest req, String headerIdempotencyKey) {
        String idempotencyKey = normalizeKey(headerIdempotencyKey != null ? headerIdempotencyKey : req.idempotencyKey());
        if (idempotencyKey != null) {
            Optional<Booking> existing = bookingRepository.findByCustomerIdAndIdempotencyKey(customerId, idempotencyKey);
            if (existing.isPresent()) {
                return toResponse(existing.get(), deliveryLogRepository.findByBookingIdOrderBySentAtDesc(existing.get().getId()));
            }
        }

        Instant now = Instant.now();
        int updated = eventRepository.atomicReserveSeats(eventId, req.seats(), EventStatus.PUBLISHED, now);

        if (updated == 0) {
            Event current = eventRepository.findById(eventId)
                    .orElseThrow(() -> ApiException.notFound("Event not found"));
            if (current.getStatus() == EventStatus.CANCELLED) {
                throw ApiException.conflict("EVENT_CANCELLED", "Cannot book tickets for a cancelled event");
            }
            throw ApiException.conflict(
                    "INSUFFICIENT_SEATS",
                    "Requested " + req.seats() + " seat(s), but only " + current.getAvailableSeats() + " seat(s) remain"
            );
        }

        // Reload committed state inside the same transaction
        Event event = eventRepository.findById(eventId)
                .orElseThrow(() -> ApiException.notFound("Event not found"));
        User customer = userRepository.findById(customerId)
                .orElseThrow(() -> ApiException.notFound("Customer not found"));

        long totalAmountCents = Math.multiplyExact(event.getPriceCents(), req.seats());

        Booking booking = Booking.builder()
                .bookingReference(generateBookingReference())
                .event(event)
                .customer(customer)
                .seats(req.seats())
                .totalAmountCents(totalAmountCents)
                .status(BookingStatus.CONFIRMED)
                .idempotencyKey(idempotencyKey)
                .build();

        Booking saved = bookingRepository.save(booking);

        // Background Task 1: Enqueue confirmation email atomically with the booking
        jobEnqueueService.enqueueBookingConfirmation(saved, event, customer);

        return toResponse(saved, List.of());
    }

    @Transactional
    public BookingResponse cancelBooking(UUID bookingId, UUID customerId) {
        Booking booking = bookingRepository.findWithDetailsById(bookingId)
                .orElseThrow(() -> ApiException.notFound("Booking not found"));

        if (!booking.getCustomer().getId().equals(customerId)) {
            throw ApiException.forbidden("You can only cancel your own bookings");
        }

        int cancelled = bookingRepository.atomicCancelBooking(
                bookingId, customerId, BookingStatus.CONFIRMED, BookingStatus.CANCELLED, Instant.now());
        if (cancelled == 0) {
            throw ApiException.conflict("ALREADY_CANCELLED", "This booking is already cancelled");
        }

        eventRepository.atomicReleaseSeats(booking.getEvent().getId(), booking.getSeats(), Instant.now());

        Booking reloaded = bookingRepository.findWithDetailsById(bookingId)
                .orElseThrow(() -> ApiException.notFound("Booking not found"));
        return toResponse(reloaded, deliveryLogRepository.findByBookingIdOrderBySentAtDesc(bookingId));
    }

    @Transactional(readOnly = true)
    public PageResponse<BookingResponse> getCustomerBookings(UUID customerId, Pageable pageable) {
        Page<BookingResponse> page = bookingRepository
                .findByCustomerIdOrderByCreatedAtDesc(customerId, pageable)
                .map(b -> toResponse(b, List.of()));
        return EventService.toPageResponse(page);
    }

    @Transactional(readOnly = true)
    public BookingResponse getCustomerBooking(UUID bookingId, UUID customerId) {
        Booking booking = bookingRepository.findWithDetailsById(bookingId)
                .orElseThrow(() -> ApiException.notFound("Booking not found"));
        if (!booking.getCustomer().getId().equals(customerId)) {
            throw ApiException.forbidden("You can only view your own bookings");
        }
        List<EmailDeliveryLog> logs = deliveryLogRepository.findByBookingIdOrderBySentAtDesc(bookingId);
        return toResponse(booking, logs);
    }

    @Transactional(readOnly = true)
    public PageResponse<BookingResponse> getEventBookingsForOrganizer(UUID eventId, UUID organizerId, Pageable pageable) {
        // Verifies existence and ownership
        eventService.loadOwnedEvent(eventId, organizerId);
        Page<BookingResponse> page = bookingRepository
                .findByEventIdOrderByCreatedAtDesc(eventId, pageable)
                .map(b -> toResponse(b, List.of()));
        return EventService.toPageResponse(page);
    }

    private String generateBookingReference() {
        StringBuilder sb = new StringBuilder("EVT-");
        for (int i = 0; i < 8; i++) {
            sb.append(REF_CHARS.charAt(RANDOM.nextInt(REF_CHARS.length())));
        }
        return sb.toString();
    }

    private String normalizeKey(String key) {
        if (key == null || key.isBlank()) return null;
        return key.trim();
    }

    public static BookingResponse toResponse(Booking b, List<EmailDeliveryLog> logs) {
        List<EmailDeliveryResponse> deliveryResponses = logs.stream()
                .map(l -> new EmailDeliveryResponse(
                        l.getId(),
                        l.getJobId(),
                        l.getJobType(),
                        l.getRecipientEmail(),
                        l.getSubject(),
                        l.getProvider(),
                        l.getProviderMessageId(),
                        l.getPreviewUrl(),
                        l.getStatus(),
                        l.getErrorMessage(),
                        l.getSentAt()
                ))
                .toList();

        return new BookingResponse(
                b.getId(),
                b.getBookingReference(),
                b.getEvent().getId(),
                b.getEvent().getTitle(),
                b.getEvent().getVenue(),
                b.getEvent().getStartTime(),
                b.getCustomer().getId(),
                b.getCustomer().getName(),
                b.getCustomer().getEmail(),
                b.getSeats(),
                b.getTotalAmountCents(),
                b.getStatus(),
                b.getCreatedAt(),
                b.getUpdatedAt(),
                deliveryResponses
        );
    }
}
