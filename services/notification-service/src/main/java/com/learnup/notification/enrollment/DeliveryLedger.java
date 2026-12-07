package com.learnup.notification.enrollment;

import com.learnup.notification.entity.DeliveryChannel;
import com.learnup.notification.entity.EnrollmentEventDelivery;
import com.learnup.notification.entity.DeliveryStatus;

import java.time.Instant;
import java.util.UUID;

/** The history of what was sent for which event: one row for each event, person and channel. */
public interface DeliveryLedger {

    /**
     * The row of this event, person and channel: the one that exists, or a new PENDING one. Two callers at the same
     * moment get the same row.
     */
    default EnrollmentEventDelivery open(EnrollmentEvent event, UUID recipientUserId, DeliveryChannel channel, Instant now) {
        return open(event.eventId(), event.type().wireName(), event.organizationId(), event.enrollmentId(),
                recipientUserId, channel, event.occurredAt(), now);
    }

    /**
     * The same for any event: {@code enrollmentId} is null for an event that is not about an Enrollment (for example
     * {@code PeerReviewAssigned}).
     */
    EnrollmentEventDelivery open(UUID eventId, String eventType, UUID organizationId, UUID enrollmentId,
                                 UUID recipientUserId, DeliveryChannel channel, Instant occurredAt, Instant now);

    /**
     * Takes the row for the caller before anything is sent. True: the caller owns it (status PROCESSING, one more
     * attempt) and must leave it SENT, SKIPPED or FAILED through the owner-checked API. False means final or absent;
     * a live foreign owner throws DeliveryClaimBusyException. A claim older than the lease can be taken over.
     */
    boolean claim(EnrollmentEventDelivery delivery, Instant now);

    /**
     * Immutable fencing token: delivery id, attempts and claimedAt; capture before changing delivery state.
     * Every claim increments attempts. claimedAt is truncated to microseconds to match PostgreSQL storage
     * precision and avoid false ownership loss. Ownership requires PROCESSING and exact attempts/claimedAt equality.
     */
    record Claim(UUID id, int attempts, Instant claimedAt) {
        static Claim of(EnrollmentEventDelivery row) {
            return new Claim(row.getId(), row.getAttempts(), row.getClaimedAt());
        }
    }

    /** Checks ownership before an external send. A lost claim is retryable. */
    void requireOwned(Claim claim);

    /** Only the matching PROCESSING owner may write. False means the claim was lost. */
    boolean finish(Claim claim, DeliveryStatus status, String code, Instant now);
}
