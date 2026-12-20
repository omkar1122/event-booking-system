package com.eventbooking;

import com.eventbooking.domain.entity.*;
import com.eventbooking.domain.repository.BackgroundJobRepository;
import com.eventbooking.domain.repository.BookingRepository;
import com.eventbooking.domain.repository.EmailDeliveryLogRepository;
import com.eventbooking.domain.repository.EventRepository;
import com.eventbooking.jobs.JobWorkerService;
import com.eventbooking.support.EmbeddedSmtpServer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EventBookingIntegrationTest {

    private static EmbeddedSmtpServer smtpServer;

    @DynamicPropertySource
    static void configureSmtp(DynamicPropertyRegistry registry) throws IOException {
        if (smtpServer == null) {
            smtpServer = new EmbeddedSmtpServer();
        }
        registry.add("app.email.provider", () -> "smtp");
        registry.add("app.email.smtp-host", () -> "127.0.0.1");
        registry.add("app.email.smtp-port", () -> smtpServer.getPort());
        registry.add("app.email.smtp-auth", () -> false);
        registry.add("app.email.smtp-starttls", () -> false);
    }

    @AfterAll
    static void stopSmtp() {
        if (smtpServer != null) {
            smtpServer.close();
            smtpServer = null;
        }
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private EventRepository eventRepository;
    @Autowired private BookingRepository bookingRepository;
    @Autowired private BackgroundJobRepository jobRepository;
    @Autowired private EmailDeliveryLogRepository deliveryLogRepository;
    @Autowired private JobWorkerService jobWorkerService;

    @BeforeEach
    void resetEmails() {
        smtpServer.clear();
    }

    @Test
    void rbacOwnershipAndValidationAreStrictlyEnforced() throws Exception {
        String org1Token = registerAndGetToken("Org One", uniqueEmail("org1"), "Password123!", "ORGANIZER");
        String org2Token = registerAndGetToken("Org Two", uniqueEmail("org2"), "Password123!", "ORGANIZER");
        String cust1Token = registerAndGetToken("Cust One", uniqueEmail("cust1"), "Password123!", "CUSTOMER");
        String cust2Token = registerAndGetToken("Cust Two", uniqueEmail("cust2"), "Password123!", "CUSTOMER");

        // Unauthenticated requests are rejected with 401
        mockMvc.perform(post("/api/events")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(eventJson("Unauth Event", "Main Hall", 100, 5000)))
                .andExpect(status().isUnauthorized());

        // Customer cannot create an event -> 403
        mockMvc.perform(post("/api/events")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + cust1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(eventJson("Forbidden Event", "Hall A", 50, 2000)))
                .andExpect(status().isForbidden());

        // Organizer 1 creates an event -> 201
        UUID eventId = createEvent(org1Token, "Spring Conf", "Convention Center", 50, 2500);

        // Organizer 2 cannot update Organizer 1's event -> 403
        mockMvc.perform(patch("/api/events/{id}", eventId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + org2Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"venue\":\"Hijacked Venue\"}"))
                .andExpect(status().isForbidden());

        // Organizer 2 cannot view bookings of Organizer 1's event -> 403
        mockMvc.perform(get("/api/events/{id}/bookings", eventId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + org2Token))
                .andExpect(status().isForbidden());

        // Organizer cannot book tickets -> 403
        mockMvc.perform(post("/api/events/{id}/bookings", eventId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + org1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"seats\":2}"))
                .andExpect(status().isForbidden());

        // Customer 1 books 2 seats -> 201
        UUID bookingId = createBooking(cust1Token, eventId, 2, null);

        // Customer 2 cannot view or cancel Customer 1's booking -> 403
        mockMvc.perform(get("/api/bookings/{id}", bookingId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + cust2Token))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/bookings/{id}/cancel", bookingId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + cust2Token))
                .andExpect(status().isForbidden());
    }

    @Test
    void bookingConfirmationAndEventUpdateSendRealSmtpEmails() throws Exception {
        String orgToken = registerAndGetToken("Live Org", uniqueEmail("liveorg"), "Password123!", "ORGANIZER");
        String emailA = uniqueEmail("alice");
        String emailB = uniqueEmail("bob");
        String emailC = uniqueEmail("charlie");
        String tokenA = registerAndGetToken("Alice", emailA, "Password123!", "CUSTOMER");
        String tokenB = registerAndGetToken("Bob", emailB, "Password123!", "CUSTOMER");
        String tokenC = registerAndGetToken("Charlie", emailC, "Password123!", "CUSTOMER");

        UUID eventId = createEvent(orgToken, "Cloud Summit 2026", "Grand Auditorium", 30, 4900);

        // Alice and Bob book tickets; Charlie books and cancels (should NOT receive update email!)
        UUID bookingA = createBooking(tokenA, eventId, 2, "idem-alice-1");
        createBooking(tokenB, eventId, 1, null);
        UUID bookingC = createBooking(tokenC, eventId, 3, null);

        // Idempotency replay returns the SAME booking and does NOT double-decrement seats
        MvcResult replayResult = mockMvc.perform(post("/api/events/{id}/bookings", eventId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA)
                        .header("Idempotency-Key", "idem-alice-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"seats\":2}"))
                .andExpect(status().isCreated())
                .andReturn();
        assertThat(objectMapper.readTree(replayResult.getResponse().getContentAsString()).get("id").asText())
                .isEqualTo(bookingA.toString());

        // Charlie cancels -> 3 seats restored (30 - 2 - 1 = 27)
        mockMvc.perform(post("/api/bookings/{id}/cancel", bookingC)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenC))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        Event refreshed = eventRepository.findById(eventId).orElseThrow();
        assertThat(refreshed.getAvailableSeats()).isEqualTo(27);

        // Drain all queued Background Task 1 jobs via JobWorkerService -> real SMTP!
        int processed = drainPendingJobsForEvent(eventId);
        assertThat(processed).isEqualTo(3);

        List<EmbeddedSmtpServer.ReceivedEmail> confirmEmails = smtpServer.getReceived();
        assertThat(confirmEmails).hasSize(3);
        assertThat(confirmEmails.stream().anyMatch(e ->
                e.recipients().get(0).contains(emailA) && e.rawData().contains("Booking Confirmed: Cloud Summit 2026")))
                .isTrue();

        // Delivery log is persisted and exposed to the owning customer
        mockMvc.perform(get("/api/bookings/{id}", bookingA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.emailDeliveries[0].status").value("SENT"))
                .andExpect(jsonPath("$.emailDeliveries[0].provider").value("smtp"));

        smtpServer.clear();

        // Now organizer updates venue & title -> triggers Background Task 2 fan-out (ONLY Alice & Bob!)
        mockMvc.perform(patch("/api/events/{id}", eventId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + orgToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Cloud Summit 2026 (Moved)\",\"venue\":\"Hall B Mezzanine\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.notificationsQueued").value(2))
                .andExpect(jsonPath("$.changes.length()").value(2));

        int updateProcessed = drainPendingJobsForEvent(eventId);
        assertThat(updateProcessed).isEqualTo(2);

        List<EmbeddedSmtpServer.ReceivedEmail> updateEmails = smtpServer.getReceived();
        assertThat(updateEmails).hasSize(2);

        Set<String> updateRecipients = new HashSet<>();
        for (var msg : updateEmails) {
            updateRecipients.addAll(msg.recipients());
            assertThat(msg.rawData()).contains("Event Updated: Cloud Summit 2026 (Moved)");
            assertThat(msg.rawData()).contains("Hall B Mezzanine");
        }
        assertThat(updateRecipients.stream().anyMatch(r -> r.contains(emailA))).isTrue();
        assertThat(updateRecipients.stream().anyMatch(r -> r.contains(emailB))).isTrue();
        assertThat(updateRecipients.stream().anyMatch(r -> r.contains(emailC))).isFalse();

        // Organizer can inspect email logs for the event
        mockMvc.perform(get("/api/events/{id}/email-logs", eventId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + orgToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(5));
    }

    @Test
    void concurrentBookingsNeverOversellSeats() throws Exception {
        String orgToken = registerAndGetToken("Flash Org", uniqueEmail("flashorg"), "Password123!", "ORGANIZER");
        int totalSeats = 20;
        int totalBuyers = 60;
        UUID eventId = createEvent(orgToken, "Flash Sale Concert", "Arena One", totalSeats, 10000);

        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < totalBuyers; i++) {
            tokens.add(registerAndGetToken("Buyer " + i, uniqueEmail("buyer" + i), "Password123!", "CUSTOMER"));
        }

        ExecutorService pool = Executors.newFixedThreadPool(30);
        CountDownLatch ready = new CountDownLatch(totalBuyers);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger created = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        AtomicInteger others = new AtomicInteger();

        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < totalBuyers; i++) {
            final String token = tokens.get(i);
            futures.add(pool.submit(() -> {
                ready.countDown();
                try {
                    go.await();
                    int status = mockMvc.perform(post("/api/events/{id}/bookings", eventId)
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"seats\":1}"))
                            .andReturn().getResponse().getStatus();
                    if (status == 201) created.incrementAndGet();
                    else if (status == 409) conflicts.incrementAndGet();
                    else others.incrementAndGet();
                } catch (Exception e) {
                    others.incrementAndGet();
                }
            }));
        }

        ready.await(10, TimeUnit.SECONDS);
        go.countDown();
        for (Future<?> f : futures) {
            f.get(30, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(others.get()).isZero();
        assertThat(created.get()).isEqualTo(totalSeats);
        assertThat(conflicts.get()).isEqualTo(totalBuyers - totalSeats);

        Event finalEvent = eventRepository.findById(eventId).orElseThrow();
        assertThat(finalEvent.getAvailableSeats()).isZero();
        assertThat(bookingRepository.sumSeatsByEventIdAndStatus(eventId, BookingStatus.CONFIRMED)).isEqualTo(totalSeats);

        // Exactly 20 confirmation jobs queued (zero for rejected 409s!)
        assertThat(jobRepository.countByEventIdAndStatus(eventId, JobStatus.PENDING)).isEqualTo(totalSeats);
    }

    private int drainPendingJobsForEvent(UUID eventId) {
        int count = 0;
        List<BackgroundJob> pending = jobRepository.findByEventIdOrderByCreatedAtDesc(eventId, PageRequest.of(0, 200))
                .getContent().stream()
                .filter(j -> j.getStatus() == JobStatus.PENDING)
                .toList();
        for (BackgroundJob job : pending) {
            int claimed = claimJobTx(job.getId());
            if (claimed == 1) {
                jobWorkerService.processClaimedJob(job.getId());
                count++;
            }
        }
        return count;
    }

    @Autowired private org.springframework.transaction.support.TransactionTemplate txTemplate;

    private int claimJobTx(UUID jobId) {
        Integer result = txTemplate.execute(s ->
                jobRepository.claimJob(jobId, JobStatus.PENDING, JobStatus.PROCESSING, "test-worker", Instant.now()));
        return result != null ? result : 0;
    }

    private String registerAndGetToken(String name, String email, String password, String role) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "name", name, "email", email, "password", password, "role", role));
        MvcResult result = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode json = objectMapper.readTree(result.getResponse().getContentAsString());
        return json.get("accessToken").asText();
    }

    private UUID createEvent(String orgToken, String title, String venue, int seats, long priceCents) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/events")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + orgToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(eventJson(title, venue, seats, priceCents)))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asText());
    }

    private UUID createBooking(String custToken, UUID eventId, int seats, String idemKey) throws Exception {
        var req = post("/api/events/{id}/bookings", eventId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + custToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"seats\":" + seats + "}");
        if (idemKey != null) {
            req.header("Idempotency-Key", idemKey);
        }
        MvcResult result = mockMvc.perform(req)
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asText());
    }

    private String eventJson(String title, String venue, int seats, long priceCents) throws Exception {
        Instant start = Instant.now().plus(7, ChronoUnit.DAYS);
        Instant end = start.plus(3, ChronoUnit.HOURS);
        return objectMapper.writeValueAsString(Map.of(
                "title", title,
                "description", "A great live event with keynote talks and networking.",
                "venue", venue,
                "startTime", start.toString(),
                "endTime", end.toString(),
                "priceCents", priceCents,
                "totalSeats", seats
        ));
    }

    private String uniqueEmail(String prefix) {
        return prefix + "+" + UUID.randomUUID().toString().substring(0, 8) + "@test.local";
    }
}
