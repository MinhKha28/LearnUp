package com.learnup.notification.enrollment;

import com.learnup.notification.client.Recipient;
import com.learnup.notification.dto.CreateNotificationRequest;
import com.learnup.notification.dto.EmailLogResponse;
import com.learnup.notification.dto.SendEmailRequest;
import com.learnup.notification.entity.DeliveryChannel;
import com.learnup.notification.entity.DeliveryStatus;
import com.learnup.notification.entity.EnrollmentEventDelivery;
import com.learnup.notification.service.EmailDeliveryService;
import com.learnup.notification.service.NotificationService;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

/** Channel work is fenced by the immutable attempt/time token captured before every write. */
class ChannelDelivery {
    private final DeliveryLedger ledger;
    private final NotificationService notifications;
    private final EmailDeliveryService emails;
    private final TransactionTemplate transaction;
    private final Clock clock;

    ChannelDelivery(DeliveryLedger ledger, NotificationService notifications, EmailDeliveryService emails,
                    TransactionTemplate transaction, Clock clock) {
        this.ledger = ledger;
        this.notifications = notifications;
        this.emails = emails;
        this.transaction = transaction;
        this.clock = clock;
    }

    boolean sendInApp(UUID organizationId, UUID recipientUserId, EnrollmentEventDelivery delivery,
                      EnrollmentMessage message) {
        DeliveryLedger.Claim claim = DeliveryLedger.Claim.of(delivery);
        try {
            transaction.executeWithoutResult(status -> {
                notifications.sendNotification(new CreateNotificationRequest(organizationId, recipientUserId,
                        message.title(), message.text(), message.type(), DeliveryChannel.IN_APP.name(), message.metadata()));
                // A lost fence must roll back the notice in this same transaction.
                complete(claim, delivery, DeliveryStatus.SENT, null, true);
            });
            return true;
        } catch (DependencyUnavailableException lost) {
            failIfOwned(claim, delivery, "IN_APP_FAILED");
            throw lost;
        } catch (RuntimeException failure) {
            failIfOwned(claim, delivery, "IN_APP_FAILED");
            return false;
        }
    }

    boolean sendEmail(EnrollmentEventDelivery delivery, Recipient recipient, EnrollmentMessage message) {
        DeliveryLedger.Claim claim = DeliveryLedger.Claim.of(delivery);
        if (!recipient.hasEmail()) {
            complete(claim, delivery, DeliveryStatus.SKIPPED, "NO_EMAIL", false);
            return true;
        }
        try {
            ledger.requireOwned(claim);
            EmailLogResponse result = emails.sendEmail(new SendEmailRequest(
                    recipient.email(), message.emailSubject(), message.emailHtml(), message.type()));
            if (result != null && "FAILED".equals(result.getStatus())) {
                failIfOwned(claim, delivery, "EMAIL_FAILED");
                return false;
            }
            complete(claim, delivery, DeliveryStatus.SENT, null, true);
            return true;
        } catch (DependencyUnavailableException lost) {
            failIfOwned(claim, delivery, "EMAIL_FAILED");
            throw lost;
        } catch (RuntimeException failure) {
            failIfOwned(claim, delivery, "EMAIL_FAILED");
            return false;
        }
    }

    void skip(List<EnrollmentEventDelivery> rows, String code) {
        for (EnrollmentEventDelivery row : rows) {
            complete(DeliveryLedger.Claim.of(row), row, DeliveryStatus.SKIPPED, code, false);
        }
    }

    void fail(List<EnrollmentEventDelivery> rows, String code) {
        for (EnrollmentEventDelivery row : rows) {
            failIfOwned(DeliveryLedger.Claim.of(row), row, code);
        }
    }

    private void failIfOwned(DeliveryLedger.Claim claim, EnrollmentEventDelivery row, String code) {
        complete(claim, row, DeliveryStatus.FAILED, code, false);
    }

    private void complete(DeliveryLedger.Claim claim, EnrollmentEventDelivery row,
                          DeliveryStatus status, String code, boolean requireCompletion) {
        java.time.Instant now = clock.instant();
        if (!ledger.finish(claim, status, code, now)) {
            if (requireCompletion) throw new DependencyUnavailableException("DELIVERY_CLAIM_LOST");
            return;
        }
        // Keep local cleanup state consistent only after the owner-checked write succeeded.
        if (status == DeliveryStatus.SENT) row.markSent(now);
        else if (status == DeliveryStatus.SKIPPED) row.markSkipped(code, now);
        else row.markFailed(code, now);
    }

    /** Release only claims this call still owns; never overwrite a takeover. */
    void releaseUnfinished(List<EnrollmentEventDelivery> rows) {
        for (EnrollmentEventDelivery row : rows) {
            if (row.getStatus() == DeliveryStatus.PROCESSING) {
                try {
                    failIfOwned(DeliveryLedger.Claim.of(row), row, "INTERRUPTED");
                } catch (RuntimeException ignored) {
                    // The lease remains the fallback if cleanup itself cannot reach the database.
                }
            }
        }
    }
}
