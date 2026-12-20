package com.eventbooking.domain.repository;

import com.eventbooking.domain.entity.BackgroundJob;
import com.eventbooking.domain.entity.JobStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface BackgroundJobRepository extends JpaRepository<BackgroundJob, UUID> {

    @Query("""
            SELECT j.id FROM BackgroundJob j
            WHERE j.status = :pendingStatus
              AND j.nextRunAt <= :now
            ORDER BY j.nextRunAt ASC, j.createdAt ASC
            """)
    List<UUID> findDueJobIds(
            @Param("pendingStatus") JobStatus pendingStatus,
            @Param("now") Instant now,
            Pageable pageable
    );

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE BackgroundJob j
            SET j.status = :processingStatus,
                j.lockedBy = :workerId,
                j.lockedAt = :now,
                j.attempts = j.attempts + 1,
                j.updatedAt = :now
            WHERE j.id = :jobId
              AND j.status = :pendingStatus
            """)
    int claimJob(
            @Param("jobId") UUID jobId,
            @Param("pendingStatus") JobStatus pendingStatus,
            @Param("processingStatus") JobStatus processingStatus,
            @Param("workerId") String workerId,
            @Param("now") Instant now
    );

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE BackgroundJob j
            SET j.status = :pendingStatus,
                j.lockedBy = NULL,
                j.lockedAt = NULL,
                j.nextRunAt = :now,
                j.updatedAt = :now
            WHERE j.status = :processingStatus
              AND j.lockedAt < :staleBefore
            """)
    int recoverStaleLocks(
            @Param("processingStatus") JobStatus processingStatus,
            @Param("pendingStatus") JobStatus pendingStatus,
            @Param("staleBefore") Instant staleBefore,
            @Param("now") Instant now
    );

    Page<BackgroundJob> findByEventIdOrderByCreatedAtDesc(UUID eventId, Pageable pageable);

    long countByStatus(JobStatus status);

    long countByEventIdAndStatus(UUID eventId, JobStatus status);
}
