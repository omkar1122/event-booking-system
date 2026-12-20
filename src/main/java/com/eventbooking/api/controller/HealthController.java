package com.eventbooking.api.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;

@RestController
@RequestMapping("/api/health")
public class HealthController {

    @Value("${app.email.provider:ethereal}")
    private String emailProvider;

    @Value("${app.jobs.enabled:true}")
    private boolean jobsEnabled;

    @GetMapping
    public ResponseEntity<Map<String, Object>> health() {
        return ResponseEntity.ok(Map.of(
                "status", "UP",
                "service", "event-booking-api",
                "emailProvider", emailProvider,
                "jobsEnabled", jobsEnabled,
                "timestamp", Instant.now().toString()
        ));
    }
}
