package com.eventbooking.domain.repository;

import com.eventbooking.domain.entity.Booking;
import com.eventbooking.domain.entity.BookingStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface BookingRepository extends JpaRepository<Booking, UUID> {

    @EntityGraph(attributePaths = {"event", "event.organizer", "customer"})
    Page<Booking> findByCustomerIdOrderByCreatedAtDesc(UUID customerId, Pageable pageable);

    @EntityGraph(attributePaths = {"event", "event.organizer", "customer"})
    Page<Booking> findByEventIdOrderByCreatedAtDesc(UUID eventId, Pageable pageable);

    @EntityGraph(attributePaths = {"event", "event.organizer", "customer"})
    Optional<Booking> findWithDetailsById(UUID id);

    @EntityGraph(attributePaths = {"event", "event.organizer", "customer"})
    Optional<Booking> findByCustomerIdAndIdempotencyKey(UUID customerId, String idempotencyKey);

    @Query("""
            SELECT DISTINCT b.customer
            FROM Booking b
            WHERE b.event.id = :eventId
              AND b.status = :status
            """)
    List<com.eventbooking.domain.entity.User> findDistinctCustomersByEventIdAndStatus(
            @Param("eventId") UUID eventId,
            @Param("status") BookingStatus status
    );

    @Query("""
            SELECT COALESCE(SUM(b.seats), 0)
            FROM Booking b
            WHERE b.event.id = :eventId
              AND b.status = :status
            """)
    int sumSeatsByEventIdAndStatus(
            @Param("eventId") UUID eventId,
            @Param("status") BookingStatus status
    );

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE Booking b
            SET b.status = :cancelledStatus,
                b.updatedAt = :now
            WHERE b.id = :bookingId
              AND b.customer.id = :customerId
              AND b.status = :confirmedStatus
            """)
    int atomicCancelBooking(
            @Param("bookingId") UUID bookingId,
            @Param("customerId") UUID customerId,
            @Param("confirmedStatus") BookingStatus confirmedStatus,
            @Param("cancelledStatus") BookingStatus cancelledStatus,
            @Param("now") Instant now
    );
}
