package com.eventbooking.jobs;

import com.eventbooking.domain.entity.*;
import com.eventbooking.domain.repository.BackgroundJobRepository;
import com.eventbooking.domain.repository.EmailDeliveryLogRepository;
import com.eventbooking.email.EmailMessage;
import com.eventbooking.email.EmailSendResult;
import com.eventbooking.email.EmailService;
import com.eventbooking.email.EmailTemplates;
import com.eventbooking.jobs.JobPayloads.BookingConfirmationPayload;
import com.eventbooking.jobs.JobPayloads.EventUpdateNotificationPayload;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;

/**
 * Persistent background job processor reading from the transactional outbox table.
 * Features:
 *  - Atomic optimistic claiming (safe with multiple worker instances)
 *  - Stale lock recovery if a worker crashes while processing
 *  - Bounded concurrent execution via jobWorkerExecutor
 *  - Exponential backoff retries + DEAD_LETTER state after maxAttempts
 *  - Persistent EmailDeliveryLog audit record for every real send attempt
 */
@Service
@Slf4j
public class JobWorkerService {

    private final BackgroundJobRepository jobRepository;
    private final EmailDeliveryLogRepository deliveryLogRepository;
    private final EmailService emailService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate txTemplate;
    private final ExecutorService executorService;
    private final String workerId;

    @Value("${app.jobs.enabled:true}")
    private boolean jobsEnabled;

    @Value("${app.jobs.batch-size:25}")
    private int batchSize;

    @Value("${app.jobs.stale-lock-seconds:120}")
    private long staleLockSeconds;

    @Value("${app.jobs.base-retry-delay-seconds:5}")
    private long baseRetryDelaySeconds;

    @Value("${app.jobs.max-retry-delay-seconds:1800}")
    private long maxRetryDelaySeconds;

    public JobWorkerService(
            BackgroundJobRepository jobRepository,
            EmailDeliveryLogRepository deliveryLogRepository,
            EmailService emailService,
            ObjectMapper objectMapper,
            TransactionTemplate txTemplate,
            @Qualifier("jobWorkerExecutor") ExecutorService executorService
    ) {
        this.jobRepository = jobRepository;
        this.deliveryLogRepository = deliveryLogRepository;
        this.emailService = emailService;
        this.objectMapper = objectMapper;
        this.txTemplate = txTemplate;
        this.executorService = executorService;
        this.workerId = "worker-" + ManagementFactory.getRuntimeMXBean().getName();
    }

    @Scheduled(fixedDelayString = "${app.jobs.poll-interval-ms:1000}")
    public void pollAndDispatch() {
        if (!jobsEnabled) return;

        try {
            recoverStaleLocks();

            List<UUID> dueIds = jobRepository.findDueJobIds(
                    JobStatus.PENDING, Instant.now(), PageRequest.of(0, Math.max(1, batchSize)));

            for (UUID jobId : dueIds) {
                Boolean claimed = txTemplate.execute(status ->
                        jobRepository.claimJob(jobId, JobStatus.PENDING, JobStatus.PROCESSING, workerId, Instant.now()) == 1
                );
                if (Boolean.TRUE.equals(claimed)) {
                    executorService.submit(() -> processClaimedJob(jobId));
                }
            }
        } catch (Exception e) {
            log.error("Error in background job polling loop: {}", e.getMessage());
        }
    }

    private void recoverStaleLocks() {
        Instant now = Instant.now();
        Instant staleBefore = now.minusSeconds(Math.max(10, staleLockSeconds));
        Integer recovered = txTemplate.execute(status ->
                jobRepository.recoverStaleLocks(JobStatus.PROCESSING, JobStatus.PENDING, staleBefore, now)
        );
        if (recovered != null && recovered > 0) {
            log.warn("Recovered {} stale background job lock(s)", recovered);
        }
    }

    /**
     * Public so integration tests can drive deterministic execution without sleep loops.
     */
    public void processClaimedJob(UUID jobId) {
        BackgroundJob job = jobRepository.findById(jobId).orElse(null);
        if (job == null || job.getStatus() != JobStatus.PROCESSING) {
            return;
        }

        EmailMessage email = null;
        try {
            email = buildEmail(job);
            EmailSendResult result = emailService.send(email);
            final EmailMessage sentEmail = email;

            txTemplate.executeWithoutResult(status -> {
                deliveryLogRepository.save(EmailDeliveryLog.builder()
                        .jobId(job.getId())
                        .jobType(job.getJobType())
                        .eventId(job.getEventId())
                        .bookingId(job.getBookingId())
                        .recipientEmail(sentEmail.to())
                        .subject(sentEmail.subject())
                        .provider(result.provider())
                        .providerMessageId(result.messageId())
                        .previewUrl(result.previewUrl())
                        .status(EmailDeliveryStatus.SENT)
                        .sentAt(Instant.now())
                        .build());

                BackgroundJob fresh = jobRepository.findById(job.getId()).orElseThrow();
                fresh.setStatus(JobStatus.COMPLETED);
                fresh.setLockedBy(null);
                fresh.setLockedAt(null);
                fresh.setLastError(null);
                fresh.setCompletedAt(Instant.now());
                jobRepository.save(fresh);
            });

            log.info("Job {} ({}) delivered via {} to {} (messageId={})",
                    job.getId(), job.getJobType(), result.provider(), email.to(), result.messageId());
        } catch (Exception ex) {
            String errorMsg = truncate(ex.getMessage(), 2000);
            final EmailMessage failedEmail = email;

            txTemplate.executeWithoutResult(status -> {
                deliveryLogRepository.save(EmailDeliveryLog.builder()
                        .jobId(job.getId())
                        .jobType(job.getJobType())
                        .eventId(job.getEventId())
                        .bookingId(job.getBookingId())
                        .recipientEmail(failedEmail != null ? failedEmail.to() : job.getRecipientEmail())
                        .subject(failedEmail != null ? failedEmail.subject() : job.getJobType().name())
                        .provider(emailService.getActiveProvider())
                        .status(EmailDeliveryStatus.FAILED)
                        .errorMessage(errorMsg)
                        .sentAt(Instant.now())
                        .build());

                BackgroundJob fresh = jobRepository.findById(job.getId()).orElseThrow();
                fresh.setLockedBy(null);
                fresh.setLockedAt(null);
                fresh.setLastError(errorMsg);
                if (fresh.getAttempts() >= fresh.getMaxAttempts()) {
                    fresh.setStatus(JobStatus.DEAD_LETTER);
                    log.error("Job {} ({}) moved to DEAD_LETTER after {} attempts: {}",
                            fresh.getId(), fresh.getJobType(), fresh.getAttempts(), errorMsg);
                } else {
                    long delaySeconds = computeBackoffSeconds(fresh.getAttempts());
                    fresh.setStatus(JobStatus.PENDING);
                    fresh.setNextRunAt(Instant.now().plusSeconds(delaySeconds));
                    log.warn("Job {} ({}) failed (attempt {}/{}), retrying in {}s: {}",
                            fresh.getId(), fresh.getJobType(), fresh.getAttempts(), fresh.getMaxAttempts(), delaySeconds, errorMsg);
                }
                jobRepository.save(fresh);
            });
        }
    }

    private EmailMessage buildEmail(BackgroundJob job) throws Exception {
        return switch (job.getJobType()) {
            case BOOKING_CONFIRMATION_EMAIL -> {
                BookingConfirmationPayload payload = objectMapper.readValue(
                        job.getPayloadJson(), BookingConfirmationPayload.class);
                yield EmailTemplates.bookingConfirmation(payload);
            }
            case EVENT_UPDATE_NOTIFICATION_EMAIL -> {
                EventUpdateNotificationPayload payload = objectMapper.readValue(
                        job.getPayloadJson(), EventUpdateNotificationPayload.class);
                yield EmailTemplates.eventUpdated(payload);
            }
        };
    }

    private long computeBackoffSeconds(int attempt) {
        int exponent = Math.max(0, Math.min(attempt - 1, 10));
        long delay = baseRetryDelaySeconds * (1L << exponent);
        return Math.min(delay, maxRetryDelaySeconds);
    }

    private String truncate(String s, int maxLen) {
        if (s == null) return "Unknown error";
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }
}
