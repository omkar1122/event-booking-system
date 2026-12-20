package com.eventbooking.api.dto;

import com.eventbooking.domain.entity.EventStatus;
import jakarta.validation.constraints.*;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class EventDtos {

    private EventDtos() {}

    public record CreateEventRequest(
            @NotBlank @Size(min = 3, max = 200) String title,
            @NotBlank @Size(min = 5, max = 5000) String description,
            @NotBlank @Size(min = 2, max = 255) String venue,
            @NotNull Instant startTime,
            @NotNull Instant endTime,
            @Min(0) long priceCents,
            @Min(1) @Max(1_000_000) int totalSeats
    ) {}

    public record UpdateEventRequest(
            @Size(min = 3, max = 200) String title,
            @Size(min = 5, max = 5000) String description,
            @Size(min = 2, max = 255) String venue,
            Instant startTime,
            Instant endTime,
            @Min(0) Long priceCents,
            @Min(1) @Max(1_000_000) Integer totalSeats
    ) {}

    public record EventResponse(
            UUID id,
            UUID organizerId,
            String organizerName,
            String title,
            String description,
            String venue,
            Instant startTime,
            Instant endTime,
            long priceCents,
            int totalSeats,
            int availableSeats,
            EventStatus status,
            int updateSequence,
            Instant createdAt,
            Instant updatedAt
    ) {}

    public record EventUpdateResponse(
            EventResponse event,
            List<String> changes,
            int notificationsQueued
    ) {}
}
