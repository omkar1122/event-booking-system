package com.eventbooking.jobs;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class JobPayloads {

    private JobPayloads() {}

    public record BookingConfirmationPayload(
            UUID bookingId,
            String bookingReference,
            UUID eventId,
            String eventTitle,
            String eventVenue,
            Instant eventStartTime,
            Instant eventEndTime,
            String customerName,
            String customerEmail,
            int seats,
            long totalAmountCents
    ) {}

    public record EventUpdateNotificationPayload(
            UUID eventId,
            int updateSequence,
            String eventTitle,
            String eventVenue,
            Instant eventStartTime,
            Instant eventEndTime,
            String eventStatus,
            String customerName,
            String customerEmail,
            List<String> changes
    ) {}
}
