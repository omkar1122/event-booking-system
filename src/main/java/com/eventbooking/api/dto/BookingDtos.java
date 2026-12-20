package com.eventbooking.api.dto;

import com.eventbooking.domain.entity.BookingStatus;
import com.eventbooking.domain.entity.EmailDeliveryStatus;
import com.eventbooking.domain.entity.JobStatus;
import com.eventbooking.domain.entity.JobType;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class BookingDtos {

    private BookingDtos() {}

    public record CreateBookingRequest(
            @Min(1) @Max(50) int seats,
            @Size(max = 128) String idempotencyKey
    ) {}

    public record BookingResponse(
            UUID id,
            String bookingReference,
            UUID eventId,
            String eventTitle,
            String eventVenue,
            Instant eventStartTime,
            UUID customerId,
            String customerName,
            String customerEmail,
            int seats,
            long totalAmountCents,
            BookingStatus status,
            Instant createdAt,
            Instant updatedAt,
            List<EmailDeliveryResponse> emailDeliveries
    ) {}

    public record EmailDeliveryResponse(
            UUID id,
            UUID jobId,
            JobType jobType,
            String recipientEmail,
            String subject,
            String provider,
            String providerMessageId,
            String previewUrl,
            EmailDeliveryStatus status,
            String errorMessage,
            Instant sentAt
    ) {}

    public record JobResponse(
            UUID id,
            JobType jobType,
            UUID eventId,
            UUID bookingId,
            String recipientEmail,
            JobStatus status,
            int attempts,
            int maxAttempts,
            Instant nextRunAt,
            String lastError,
            Instant createdAt,
            Instant completedAt
    ) {}

    public record JobStatsResponse(
            long pending,
            long processing,
            long completed,
            long deadLetter,
            String emailProvider,
            String etherealInboxUrl
    ) {}

    public record PageResponse<T>(
            List<T> content,
            int page,
            int size,
            long totalElements,
            int totalPages
    ) {}
}
