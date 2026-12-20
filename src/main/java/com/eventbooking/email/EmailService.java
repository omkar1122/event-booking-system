package com.eventbooking.email;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.internet.MimeMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/**
 * Sends real emails via one of three configured providers:
 *  - resend:   Resend HTTPS API (POST https://api.resend.com/emails)
 *  - smtp:     Any SMTP server (Gmail App Password, Brevo, Mailtrap, Mailgun, local SMTP capture)
 *  - ethereal: Auto-provisioned real Ethereal SMTP inbox (zero API key required for testing)
 *
 * There is intentionally NO console-only mock provider; every send performs real network/SMTP I/O.
 */
@Service
@Slf4j
public class EmailService {

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    private final String provider;
    private final String fromAddress;
    private final String resendApiKey;
    private final String resendApiUrl;
    private final String smtpHost;
    private final int smtpPort;
    private final String smtpUsername;
    private final String smtpPassword;
    private final boolean smtpAuth;
    private final boolean smtpStarttls;
    private final String etherealApiUrl;

    private volatile JavaMailSenderImpl cachedMailSender;
    private volatile String etherealUser;
    private volatile String etherealInboxUrl;
    private volatile String effectiveFrom;

    public EmailService(
            ObjectMapper objectMapper,
            @Value("${app.email.provider:ethereal}") String provider,
            @Value("${app.email.from:Event Booking <noreply@eventbooking.local>}") String fromAddress,
            @Value("${app.email.resend-api-key:}") String resendApiKey,
            @Value("${app.email.resend-api-url:https://api.resend.com/emails}") String resendApiUrl,
            @Value("${app.email.smtp-host:}") String smtpHost,
            @Value("${app.email.smtp-port:587}") int smtpPort,
            @Value("${app.email.smtp-username:}") String smtpUsername,
            @Value("${app.email.smtp-password:}") String smtpPassword,
            @Value("${app.email.smtp-auth:true}") boolean smtpAuth,
            @Value("${app.email.smtp-starttls:true}") boolean smtpStarttls,
            @Value("${app.email.ethereal-api-url:https://api.nodemailer.com/user}") String etherealApiUrl
    ) {
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        this.provider = provider == null ? "ethereal" : provider.trim().toLowerCase();
        this.fromAddress = fromAddress;
        this.resendApiKey = resendApiKey;
        this.resendApiUrl = resendApiUrl;
        this.smtpHost = smtpHost;
        this.smtpPort = smtpPort;
        this.smtpUsername = smtpUsername;
        this.smtpPassword = smtpPassword;
        this.smtpAuth = smtpAuth;
        this.smtpStarttls = smtpStarttls;
        this.etherealApiUrl = etherealApiUrl;
        this.effectiveFrom = fromAddress;
    }

    public String getActiveProvider() {
        return provider;
    }

    public String getEtherealInboxUrl() {
        return etherealInboxUrl;
    }

    public EmailSendResult send(EmailMessage message) {
        return switch (provider) {
            case "resend" -> sendViaResend(message);
            case "smtp" -> sendViaSmtp(message, getOrCreateSmtpSender(), effectiveFrom, null);
            case "ethereal" -> sendViaEthereal(message);
            default -> throw new IllegalStateException("Unsupported EMAIL_PROVIDER: " + provider + " (expected resend, smtp, or ethereal)");
        };
    }

    private EmailSendResult sendViaResend(EmailMessage message) {
        if (resendApiKey == null || resendApiKey.isBlank()) {
            throw new IllegalStateException("RESEND_API_KEY must be set when EMAIL_PROVIDER=resend");
        }
        try {
            String body = objectMapper.writeValueAsString(Map.of(
                    "from", fromAddress,
                    "to", List.of(message.to()),
                    "subject", message.subject(),
                    "text", message.plainText(),
                    "html", message.htmlBody()
            ));

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(resendApiUrl))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + resendApiKey.trim())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new RuntimeException("Resend API returned HTTP " + response.statusCode() + ": " + response.body());
            }

            JsonNode json = objectMapper.readTree(response.body());
            String messageId = json.hasNonNull("id") ? json.get("id").asText() : UUID.randomUUID().toString();
            return new EmailSendResult("resend", messageId, null);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to send email via Resend API: " + e.getMessage(), e);
        }
    }

    private EmailSendResult sendViaEthereal(EmailMessage message) {
        JavaMailSenderImpl sender = getOrCreateEtherealSender();
        String from = (etherealUser != null && !etherealUser.isBlank())
                ? "Event Booking <" + etherealUser + ">"
                : effectiveFrom;
        return sendViaSmtp(message, sender, from, etherealInboxUrl);
    }

    private EmailSendResult sendViaSmtp(EmailMessage message, JavaMailSenderImpl sender, String from, String previewUrl) {
        try {
            MimeMessage mime = sender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(mime, true, StandardCharsets.UTF_8.name());
            helper.setFrom(from);
            helper.setTo(message.to());
            helper.setSubject(message.subject());
            helper.setText(message.plainText(), message.htmlBody());
            mime.saveChanges();

            String messageId = mime.getMessageID();
            sender.send(mime);

            return new EmailSendResult(provider, messageId != null ? messageId : UUID.randomUUID().toString(), previewUrl);
        } catch (Exception e) {
            throw new RuntimeException("SMTP delivery failed (" + provider + "): " + e.getMessage(), e);
        }
    }

    private JavaMailSenderImpl getOrCreateSmtpSender() {
        JavaMailSenderImpl current = cachedMailSender;
        if (current != null) return current;
        synchronized (this) {
            if (cachedMailSender != null) return cachedMailSender;
            if (smtpHost == null || smtpHost.isBlank()) {
                throw new IllegalStateException("SMTP_HOST must be set when EMAIL_PROVIDER=smtp");
            }
            JavaMailSenderImpl sender = buildMailSender(smtpHost, smtpPort, smtpUsername, smtpPassword, smtpAuth, smtpStarttls);
            cachedMailSender = sender;
            return sender;
        }
    }

    private JavaMailSenderImpl getOrCreateEtherealSender() {
        JavaMailSenderImpl current = cachedMailSender;
        if (current != null) return current;
        synchronized (this) {
            if (cachedMailSender != null) return cachedMailSender;
            try {
                String payload = objectMapper.writeValueAsString(Map.of(
                        "requestor", "event-booking-api",
                        "version", "1.0.0"
                ));
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(etherealApiUrl))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                        .build();

                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new RuntimeException("Ethereal account provisioning failed: HTTP " + resp.statusCode() + " " + resp.body());
                }

                JsonNode json = objectMapper.readTree(resp.body());
                String user = json.get("user").asText();
                String pass = json.get("pass").asText();
                JsonNode smtp = json.get("smtp");
                String host = smtp.get("host").asText();
                int port = smtp.get("port").asInt();
                String webUrl = json.hasNonNull("web") ? json.get("web").asText() : "https://ethereal.email";

                this.etherealUser = user;
                this.etherealInboxUrl = webUrl + "/messages";
                this.effectiveFrom = "Event Booking <" + user + ">";
                this.cachedMailSender = buildMailSender(host, port, user, pass, true, true);

                log.info("Provisioned Ethereal real SMTP test account: user={} host={}:{} inbox={} (password available in local debug only; configure RESEND_API_KEY or SMTP_* for real customer inboxes)",
                        user, host, port, this.etherealInboxUrl);
                return this.cachedMailSender;
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException("Failed to initialize Ethereal SMTP test inbox: " + e.getMessage(), e);
            }
        }
    }

    private JavaMailSenderImpl buildMailSender(String host, int port, String username, String password, boolean auth, boolean starttls) {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost(host);
        sender.setPort(port);
        if (username != null && !username.isBlank()) {
            sender.setUsername(username);
        }
        if (password != null && !password.isBlank()) {
            sender.setPassword(password);
        }
        Properties props = sender.getJavaMailProperties();
        props.put("mail.transport.protocol", "smtp");
        props.put("mail.smtp.auth", String.valueOf(auth));
        props.put("mail.smtp.starttls.enable", String.valueOf(starttls));
        props.put("mail.smtp.connectiontimeout", "10000");
        props.put("mail.smtp.timeout", "15000");
        props.put("mail.smtp.writetimeout", "15000");
        return sender;
    }
}
