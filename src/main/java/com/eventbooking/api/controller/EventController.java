package com.eventbooking.api.controller;

import com.eventbooking.api.dto.BookingDtos.BookingResponse;
import com.eventbooking.api.dto.BookingDtos.PageResponse;
import com.eventbooking.api.dto.EventDtos.*;
import com.eventbooking.security.AuthenticatedUser;
import com.eventbooking.service.BookingService;
import com.eventbooking.service.EventService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.UUID;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class EventController {

    private final EventService eventService;
    private final BookingService bookingService;

    /**
     * Public: browse/search published events with pagination and filters.
     */
    @GetMapping("/events")
    public ResponseEntity<PageResponse<EventResponse>> browseEvents(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String venue,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @RequestParam(defaultValue = "false") boolean availableOnly,
            @RequestParam(defaultValue = "false") boolean includeCancelled,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        Pageable pageable = PageRequest.of(Math.max(0, page), clampSize(size), Sort.by("startTime").ascending());
        return ResponseEntity.ok(eventService.browseEvents(q, venue, from, to, availableOnly, includeCancelled, pageable));
    }

    /**
     * Public: view a single event's details and live seat availability.
     */
    @GetMapping("/events/{eventId}")
    public ResponseEntity<EventResponse> getEvent(@PathVariable UUID eventId) {
        return ResponseEntity.ok(eventService.getEvent(eventId));
    }

    /**
     * ORGANIZER only: create a new event.
     */
    @PostMapping("/events")
    @PreAuthorize("hasRole('ORGANIZER')")
    public ResponseEntity<EventResponse> createEvent(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @Valid @RequestBody CreateEventRequest request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED).body(eventService.createEvent(principal.id(), request));
    }

    /**
     * ORGANIZER only (owner): full/partial update of an event.
     * Triggers Background Task 2 (Event Update Notification fan-out email jobs).
     */
    @PutMapping("/events/{eventId}")
    @PreAuthorize("hasRole('ORGANIZER')")
    public ResponseEntity<EventUpdateResponse> updateEventPut(
            @PathVariable UUID eventId,
            @AuthenticationPrincipal AuthenticatedUser principal,
            @Valid @RequestBody UpdateEventRequest request
    ) {
        return ResponseEntity.ok(eventService.updateEvent(eventId, principal.id(), request));
    }

    /**
     * ORGANIZER only (owner): partial update of an event.
     * Triggers Background Task 2 (Event Update Notification fan-out email jobs).
     */
    @PatchMapping("/events/{eventId}")
    @PreAuthorize("hasRole('ORGANIZER')")
    public ResponseEntity<EventUpdateResponse> updateEventPatch(
            @PathVariable UUID eventId,
            @AuthenticationPrincipal AuthenticatedUser principal,
            @Valid @RequestBody UpdateEventRequest request
    ) {
        return ResponseEntity.ok(eventService.updateEvent(eventId, principal.id(), request));
    }

    /**
     * ORGANIZER only (owner): cancel an event and notify all booked customers.
     */
    @PostMapping("/events/{eventId}/cancel")
    @PreAuthorize("hasRole('ORGANIZER')")
    public ResponseEntity<EventUpdateResponse> cancelEvent(
            @PathVariable UUID eventId,
            @AuthenticationPrincipal AuthenticatedUser principal
    ) {
        return ResponseEntity.ok(eventService.cancelEvent(eventId, principal.id()));
    }

    /**
     * ORGANIZER only: list events managed by the authenticated organizer.
     */
    @GetMapping("/organizer/events")
    @PreAuthorize("hasRole('ORGANIZER')")
    public ResponseEntity<PageResponse<EventResponse>> myEvents(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        Pageable pageable = PageRequest.of(Math.max(0, page), clampSize(size));
        return ResponseEntity.ok(eventService.getOrganizerEvents(principal.id(), pageable));
    }

    /**
     * ORGANIZER only (owner): inspect bookings for an event.
     */
    @GetMapping("/events/{eventId}/bookings")
    @PreAuthorize("hasRole('ORGANIZER')")
    public ResponseEntity<PageResponse<BookingResponse>> getEventBookings(
            @PathVariable UUID eventId,
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        Pageable pageable = PageRequest.of(Math.max(0, page), clampSize(size));
        return ResponseEntity.ok(bookingService.getEventBookingsForOrganizer(eventId, principal.id(), pageable));
    }

    private int clampSize(int size) {
        return Math.min(Math.max(1, size), 100);
    }
}
