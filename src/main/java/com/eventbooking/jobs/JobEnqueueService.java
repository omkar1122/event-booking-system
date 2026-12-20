package com.eventbooking.jobs;

import com.eventbooking.domain.entity.*;
import com.eventbooking.domain.repository.BackgroundJobRepository;
import com.eventbooking.jobs.JobPayloads.BookingConfirmationPayload;
import com.eventbooking.jobs.JobPayloads.EventUpdateNotificationPayload;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class JobEnqueueService {

    private final BackgroundJobRepository jobRepository;
    private final ObjectMapper objectMapper;

    @Value("${app.jobs.max-attempts:5}")
    private int maxAttempts;

    /**
     * Enqueues a booking confirmation email job using MANDATORY transaction propagation
     * so it is strictly committed or rolled back together with the booking row (transactional outbox).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public BackgroundJob enqueueBookingConfirmation(Booking booking, Event event, User customer) {
        BookingConfirmationPayload payload = new BookingConfirmationPayload(
                booking.getId(),
                booking.getBookingReference(),
                event.getId(),
                event.getTitle(),
                event.getVenue(),
                event.getStartTime(),
                event.getEndTime(),
                customer.getName(),
                customer.getEmail(),
                booking.getSeats(),
                booking.getTotalAmountCents()
        );

        BackgroundJob job = BackgroundJob.builder()
                .jobType(JobType.BOOKING_CONFIRMATION_EMAIL)
                .dedupKey("booking-confirm:" + booking.getId())
                .eventId(event.getId())
                .bookingId(booking.getId())
                .recipientEmail(customer.getEmail())
                .payloadJson(toJson(payload))
                .status(JobStatus.PENDING)
                .attempts(0)
                .maxAttempts(maxAttempts)
                .nextRunAt(Instant.now())
                .build();

        return jobRepository.save(job);
    }

    /**
     * Fans out one independent notification job per distinct customer with a confirmed booking.
     * Running inside MANDATORY transaction propagation ensures zero lost notifications if the process crashes.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int enqueueEventUpdateNotifications(Event event, List<User> customers, List<String> changes) {
        Instant now = Instant.now();
        int count = 0;
        for (User customer : customers) {
            EventUpdateNotificationPayload payload = new EventUpdateNotificationPayload(
                    event.getId(),
                    event.getUpdateSequence(),
                    event.getTitle(),
                    event.getVenue(),
                    event.getStartTime(),
                    event.getEndTime(),
                    event.getStatus().name(),
                    customer.getName(),
                    customer.getEmail(),
                    changes
            );

            String dedupKey = "event-update:" + event.getId() + ":seq:" + event.getUpdateSequence() + ":user:" + customer.getId();
            BackgroundJob job = BackgroundJob.builder()
                    .jobType(JobType.EVENT_UPDATE_NOTIFICATION_EMAIL)
                    .dedupKey(dedupKey)
                    .eventId(event.getId())
                    .recipientEmail(customer.getEmail())
                    .payloadJson(toJson(payload))
                    .status(JobStatus.PENDING)
                    .attempts(0)
                    .maxAttempts(maxAttempts)
                    .nextRunAt(now)
                    .build();

            jobRepository.save(job);
            count++;
        }
        return count;
    }

    private String toJson(Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize job payload", e);
        }
    }
}


