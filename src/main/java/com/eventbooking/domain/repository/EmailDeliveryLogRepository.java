package com.eventbooking.domain.repository;

import com.eventbooking.domain.entity.EmailDeliveryLog;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface EmailDeliveryLogRepository extends JpaRepository<EmailDeliveryLog, UUID> {
    List<EmailDeliveryLog> findByBookingIdOrderBySentAtDesc(UUID bookingId);
    Page<EmailDeliveryLog> findByEventIdOrderBySentAtDesc(UUID eventId, Pageable pageable);
    List<EmailDeliveryLog> findByJobIdOrderBySentAtDesc(UUID jobId);
}
