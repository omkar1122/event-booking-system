package com.eventbooking.api.controller;

import com.eventbooking.api.dto.BookingDtos.*;
import com.eventbooking.domain.entity.BackgroundJob;
import com.eventbooking.domain.entity.EmailDeliveryLog;
import com.eventbooking.domain.entity.JobStatus;
import com.eventbooking.domain.repository.BackgroundJobRepository;
import com.eventbooking.domain.repository.EmailDeliveryLogRepository;
import com.eventbooking.email.EmailService;
import com.eventbooking.security.AuthenticatedUser;
import com.eventbooking.service.EventService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class JobController {

    private final BackgroundJobRepository jobRepository;
    private final EmailDeliveryLogRepository deliveryLogRepository;
    private final EventService eventService;
    private final EmailService emailService;

    /**
     * ORGANIZER only: overall job queue health statistics.
     */
    @GetMapping("/jobs/stats")
    @PreAuthorize("hasRole('ORGANIZER')")
    public ResponseEntity<JobStatsResponse> getStats() {
        return ResponseEntity.ok(new JobStatsResponse(
                jobRepository.countByStatus(JobStatus.PENDING),
                jobRepository.countByStatus(JobStatus.PROCESSING),
                jobRepository.countByStatus(JobStatus.COMPLETED),
                jobRepository.countByStatus(JobStatus.DEAD_LETTER),
                emailService.getActiveProvider(),
                emailService.getEtherealInboxUrl()
        ));
    }

    /**
     * ORGANIZER only (owner): inspect background jobs created for an event.
     */
    @GetMapping("/events/{eventId}/jobs")
    @PreAuthorize("hasRole('ORGANIZER')")
    public ResponseEntity<PageResponse<JobResponse>> getEventJobs(
            @PathVariable UUID eventId,
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        eventService.loadOwnedEvent(eventId, principal.id());
        Pageable pageable = PageRequest.of(Math.max(0, page), Math.min(Math.max(1, size), 100));
        Page<JobResponse> mapped = jobRepository
                .findByEventIdOrderByCreatedAtDesc(eventId, pageable)
                .map(JobController::toJobResponse);
        return ResponseEntity.ok(EventService.toPageResponse(mapped));
    }

    /**
     * ORGANIZER only (owner): inspect real email delivery audit logs for an event.
     */
    @GetMapping("/events/{eventId}/email-logs")
    @PreAuthorize("hasRole('ORGANIZER')")
    public ResponseEntity<PageResponse<EmailDeliveryResponse>> getEventEmailLogs(
            @PathVariable UUID eventId,
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        eventService.loadOwnedEvent(eventId, principal.id());
        Pageable pageable = PageRequest.of(Math.max(0, page), Math.min(Math.max(1, size), 100));
        Page<EmailDeliveryResponse> mapped = deliveryLogRepository
                .findByEventIdOrderBySentAtDesc(eventId, pageable)
                .map(JobController::toDeliveryResponse);
        return ResponseEntity.ok(EventService.toPageResponse(mapped));
    }

    private static JobResponse toJobResponse(BackgroundJob j) {
        return new JobResponse(
                j.getId(),
                j.getJobType(),
                j.getEventId(),
                j.getBookingId(),
                j.getRecipientEmail(),
                j.getStatus(),
                j.getAttempts(),
                j.getMaxAttempts(),
                j.getNextRunAt(),
                j.getLastError(),
                j.getCreatedAt(),
                j.getCompletedAt()
        );
    }

    private static EmailDeliveryResponse toDeliveryResponse(EmailDeliveryLog l) {
        return new EmailDeliveryResponse(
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
        );
    }
}
