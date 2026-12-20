package com.eventbooking.email;

public record EmailSendResult(
        String provider,
        String messageId,
        String previewUrl
) {}
