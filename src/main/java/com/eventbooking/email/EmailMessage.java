package com.eventbooking.email;

public record EmailMessage(
        String to,
        String subject,
        String plainText,
        String htmlBody
) {}
