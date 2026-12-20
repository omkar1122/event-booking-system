package com.eventbooking.api.controller;

import com.eventbooking.api.dto.BookingDtos.BookingResponse;
import com.eventbooking.api.dto.BookingDtos.CreateBookingRequest;
import com.eventbooking.api.dto.BookingDtos.PageResponse;
import com.eventbooking.security.AuthenticatedUser;
import com.eventbooking.service.BookingService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class BookingController {

    private final BookingService bookingService;

    /**
     * CUSTOMER only: book tickets for an event.
     * Triggers Background Task 1 (real booking confirmation email).
     */
    @PostMapping("/events/{eventId}/bookings")
    @PreAuthorize("hasRole('CUSTOMER')")
    public ResponseEntity<BookingResponse> bookTickets(
            @PathVariable UUID eventId,
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKeyHeader,
            @Valid @RequestBody CreateBookingRequest request
    ) {
        BookingResponse response = bookingService.createBooking(eventId, principal.id(), request, idempotencyKeyHeader);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    /**
     * CUSTOMER only: list authenticated customer's bookings.
     */
    @GetMapping("/bookings")
    @PreAuthorize("hasRole('CUSTOMER')")
    public ResponseEntity<PageResponse<BookingResponse>> listMyBookings(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        Pageable pageable = PageRequest.of(Math.max(0, page), Math.min(Math.max(1, size), 100));
        return ResponseEntity.ok(bookingService.getCustomerBookings(principal.id(), pageable));
    }

    /**
     * CUSTOMER only (owner): get booking details including email delivery audit logs.
     */
    @GetMapping("/bookings/{bookingId}")
    @PreAuthorize("hasRole('CUSTOMER')")
    public ResponseEntity<BookingResponse> getMyBooking(
            @PathVariable UUID bookingId,
            @AuthenticationPrincipal AuthenticatedUser principal
    ) {
        return ResponseEntity.ok(bookingService.getCustomerBooking(bookingId, principal.id()));
    }

    /**
     * CUSTOMER only (owner): cancel a confirmed booking and restore event seats.
     */
    @PostMapping("/bookings/{bookingId}/cancel")
    @PreAuthorize("hasRole('CUSTOMER')")
    public ResponseEntity<BookingResponse> cancelMyBooking(
            @PathVariable UUID bookingId,
            @AuthenticationPrincipal AuthenticatedUser principal
    ) {
        return ResponseEntity.ok(bookingService.cancelBooking(bookingId, principal.id()));
    }
}
