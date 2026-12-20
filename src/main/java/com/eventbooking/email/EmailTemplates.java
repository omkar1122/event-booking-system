package com.eventbooking.email;

import com.eventbooking.jobs.JobPayloads.BookingConfirmationPayload;
import com.eventbooking.jobs.JobPayloads.EventUpdateNotificationPayload;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.stream.Collectors;

public final class EmailTemplates {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy 'at' HH:mm 'UTC'")
            .withZone(ZoneOffset.UTC);

    private EmailTemplates() {}

    public static EmailMessage bookingConfirmation(BookingConfirmationPayload p) {
        String subject = "Booking Confirmed: " + p.eventTitle() + " (" + p.bookingReference() + ")";
        String amount = String.format("$%.2f", p.totalAmountCents() / 100.0);
        String start = FMT.format(p.eventStartTime());
        String end = FMT.format(p.eventEndTime());

        String plain = """
                Hi %s,

                Your ticket booking is confirmed!

                Booking Reference: %s
                Event: %s
                Venue: %s
                Start: %s
                End: %s
                Seats Booked: %d
                Total Amount: %s

                Thank you for booking with us!
                """.formatted(p.customerName(), p.bookingReference(), p.eventTitle(), p.eventVenue(), start, end, p.seats(), amount);

        String html = """
                <!DOCTYPE html>
                <html>
                <body style="font-family: Arial, sans-serif; color: #1f2937; line-height: 1.5; max-width: 600px; margin: 0 auto;">
                  <div style="background: #111827; color: #ffffff; padding: 20px 24px; border-radius: 8px 8px 0 0;">
                    <h2 style="margin: 0;">Booking Confirmed</h2>
                    <p style="margin: 4px 0 0; color: #d1d5db;">Reference: <strong>%s</strong></p>
                  </div>
                  <div style="border: 1px solid #e5e7eb; border-top: none; padding: 24px; border-radius: 0 0 8px 8px;">
                    <p>Hi <strong>%s</strong>,</p>
                    <p>Your seats for <strong>%s</strong> are officially confirmed.</p>
                    <table style="width: 100%%; border-collapse: collapse; margin: 16px 0;">
                      <tr><td style="padding: 8px 0; color: #6b7280;">Venue</td><td style="padding: 8px 0;"><strong>%s</strong></td></tr>
                      <tr><td style="padding: 8px 0; color: #6b7280;">Starts</td><td style="padding: 8px 0;">%s</td></tr>
                      <tr><td style="padding: 8px 0; color: #6b7280;">Ends</td><td style="padding: 8px 0;">%s</td></tr>
                      <tr><td style="padding: 8px 0; color: #6b7280;">Seats Booked</td><td style="padding: 8px 0;">%d</td></tr>
                      <tr><td style="padding: 8px 0; color: #6b7280;">Total Paid</td><td style="padding: 8px 0;"><strong>%s</strong></td></tr>
                    </table>
                    <p style="color: #6b7280; font-size: 13px;">Keep your booking reference handy for event check-in.</p>
                  </div>
                </body>
                </html>
                """.formatted(
                esc(p.bookingReference()),
                esc(p.customerName()),
                esc(p.eventTitle()),
                esc(p.eventVenue()),
                esc(start),
                esc(end),
                p.seats(),
                esc(amount)
        );

        return new EmailMessage(p.customerEmail(), subject, plain, html);
    }

    public static EmailMessage eventUpdated(EventUpdateNotificationPayload p) {
        String subject = "CANCELLED".equalsIgnoreCase(p.eventStatus())
                ? "Event Cancelled: " + p.eventTitle()
                : "Event Updated: " + p.eventTitle();
        String start = FMT.format(p.eventStartTime());
        String end = FMT.format(p.eventEndTime());

        String plainChanges = p.changes().stream()
                .map(c -> "- " + c)
                .collect(Collectors.joining("\n"));

        String htmlChanges = p.changes().stream()
                .map(c -> "<li style=\"margin-bottom: 6px;\">" + esc(c) + "</li>")
                .collect(Collectors.joining(""));

        String plain = """
                Hi %s,

                An event you booked tickets for has been updated.

                Event: %s
                Status: %s
                Venue: %s
                Start: %s
                End: %s

                Summary of Changes:
                %s

                If you have questions, please contact the event organizer.
                """.formatted(p.customerName(), p.eventTitle(), p.eventStatus(), p.eventVenue(), start, end, plainChanges);

        String headerColor = "CANCELLED".equalsIgnoreCase(p.eventStatus()) ? "#991b1b" : "#1d4ed8";
        String html = """
                <!DOCTYPE html>
                <html>
                <body style="font-family: Arial, sans-serif; color: #1f2937; line-height: 1.5; max-width: 600px; margin: 0 auto;">
                  <div style="background: %s; color: #ffffff; padding: 20px 24px; border-radius: 8px 8px 0 0;">
                    <h2 style="margin: 0;">%s</h2>
                    <p style="margin: 4px 0 0; color: #e5e7eb;">%s</p>
                  </div>
                  <div style="border: 1px solid #e5e7eb; border-top: none; padding: 24px; border-radius: 0 0 8px 8px;">
                    <p>Hi <strong>%s</strong>,</p>
                    <p>The following changes were made to an event you have confirmed tickets for:</p>
                    <ul style="background: #f9fafb; padding: 14px 20px 14px 32px; border-radius: 6px; border: 1px solid #e5e7eb;">
                      %s
                    </ul>
                    <table style="width: 100%%; border-collapse: collapse; margin: 16px 0;">
                      <tr><td style="padding: 8px 0; color: #6b7280;">Current Status</td><td style="padding: 8px 0;"><strong>%s</strong></td></tr>
                      <tr><td style="padding: 8px 0; color: #6b7280;">Venue</td><td style="padding: 8px 0;">%s</td></tr>
                      <tr><td style="padding: 8px 0; color: #6b7280;">Starts</td><td style="padding: 8px 0;">%s</td></tr>
                      <tr><td style="padding: 8px 0; color: #6b7280;">Ends</td><td style="padding: 8px 0;">%s</td></tr>
                    </table>
                  </div>
                </body>
                </html>
                """.formatted(
                headerColor,
                "CANCELLED".equalsIgnoreCase(p.eventStatus()) ? "Event Cancelled" : "Event Details Updated",
                esc(p.eventTitle()),
                esc(p.customerName()),
                htmlChanges,
                esc(p.eventStatus()),
                esc(p.eventVenue()),
                esc(start),
                esc(end)
        );

        return new EmailMessage(p.customerEmail(), subject, plain, html);
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
