package com.eventbooking.domain.repository;

import com.eventbooking.domain.entity.Event;
import com.eventbooking.domain.entity.EventStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.UUID;

public interface EventRepository extends JpaRepository<Event, UUID> {

    Page<Event> findByOrganizerIdOrderByStartTimeAsc(UUID organizerId, Pageable pageable);

    @Query("""
            SELECT e FROM Event e
            WHERE (:status IS NULL OR e.status = :status)
              AND (:query IS NULL OR LOWER(e.title) LIKE LOWER(CONCAT('%', :query, '%'))
                   OR LOWER(e.description) LIKE LOWER(CONCAT('%', :query, '%')))
              AND (:venue IS NULL OR LOWER(e.venue) LIKE LOWER(CONCAT('%', :venue, '%')))
              AND (:fromTime IS NULL OR e.startTime >= :fromTime)
              AND (:toTime IS NULL OR e.startTime <= :toTime)
              AND (:availableOnly = false OR e.availableSeats > 0)
            """)
    Page<Event> searchEvents(
            @Param("status") EventStatus status,
            @Param("query") String query,
            @Param("venue") String venue,
            @Param("fromTime") Instant fromTime,
            @Param("toTime") Instant toTime,
            @Param("availableOnly") boolean availableOnly,
            Pageable pageable
    );

    /**
     * Atomic check-and-decrement for high-concurrency booking.
     * Guarantees zero overselling without pessimistic SELECT ... FOR UPDATE or optimistic retry storms.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE Event e
            SET e.availableSeats = e.availableSeats - :seats,
                e.updatedAt = :now
            WHERE e.id = :eventId
              AND e.status = :publishedStatus
              AND e.availableSeats >= :seats
            """)
    int atomicReserveSeats(
            @Param("eventId") UUID eventId,
            @Param("seats") int seats,
            @Param("publishedStatus") EventStatus publishedStatus,
            @Param("now") Instant now
    );

    /**
     * Atomic seat restoration when a confirmed booking is cancelled.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE Event e
            SET e.availableSeats = CASE
                    WHEN e.availableSeats + :seats > e.totalSeats THEN e.totalSeats
                    ELSE e.availableSeats + :seats
                END,
                e.updatedAt = :now
            WHERE e.id = :eventId
            """)
    int atomicReleaseSeats(
            @Param("eventId") UUID eventId,
            @Param("seats") int seats,
            @Param("now") Instant now
    );
}
