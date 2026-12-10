package com.learnup.notification.enrollment;

import com.learnup.notification.config.EnrollmentEventsProperties;
import com.learnup.notification.entity.DeliveryChannel;
import com.learnup.notification.entity.DeliveryStatus;
import com.learnup.notification.entity.EnrollmentEventDelivery;
import com.learnup.notification.repository.EnrollmentEventDeliveryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/**
 * The ledger in the database. The unique key of the table is what keeps two rows from being made for one delivery.
 * Every call is its own transaction unless the caller already has one, in which case it joins it: the in-app notice
 * and the mark SENT of its row are written together.
 */
@Component
public class JpaDeliveryLedger implements DeliveryLedger {

    private static final Logger log = LoggerFactory.getLogger(JpaDeliveryLedger.class);

    private final EnrollmentEventDeliveryRepository repository;
    private final EnrollmentEventsProperties properties;
    private final TransactionTemplate transaction;

    public JpaDeliveryLedger(EnrollmentEventDeliveryRepository repository, EnrollmentEventsProperties properties,
                             PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.properties = properties;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    @Override
    public EnrollmentEventDelivery open(UUID eventId, String eventType, UUID organizationId, UUID enrollmentId,
                                        UUID recipientUserId, DeliveryChannel channel, Instant occurredAt, Instant now) {
        return repository.findByEventIdAndRecipientUserIdAndChannel(eventId, recipientUserId, channel)
                .orElseGet(() -> create(eventId, eventType, organizationId, enrollmentId, recipientUserId, channel,
                        occurredAt, now));
    }

    private EnrollmentEventDelivery create(UUID eventId, String eventType, UUID organizationId, UUID enrollmentId,
                                           UUID recipientUserId, DeliveryChannel channel, Instant occurredAt, Instant now) {
        try {
            return repository.saveAndFlush(new EnrollmentEventDelivery(
                    eventId, eventType, organizationId, enrollmentId, recipientUserId, channel, occurredAt, now));
        } catch (DataIntegrityViolationException raced) {
            // Another consumer made the row between the look and the insert: use theirs.
            return repository.findByEventIdAndRecipientUserIdAndChannel(eventId, recipientUserId, channel)
                    .orElseThrow(() -> raced);
        }
    }

    @Override
    public boolean claim(EnrollmentEventDelivery delivery, Instant now) {
        Boolean won = transaction.execute(status -> {
            // The row is locked until this transaction ends: a second handler waits here and then sees the state the
            // first one left, so only one of them finds it claimable.
            EnrollmentEventDelivery stored = repository.lockById(delivery.getId()).orElse(null);
            if (stored == null || stored.getStatus().isFinal()) {
                return false;
            }
            if (!stored.claimableAt(now, properties.getClaimLease())) {
                log.info("event=enrollment_delivery_claim_busy reason=DELIVERY_CLAIMED event_id={} channel={}",
                        stored.getEventId(), stored.getChannel());
                throw new DeliveryClaimBusyException();
            }
            stored.claimed(now.truncatedTo(ChronoUnit.MICROS));
            repository.saveAndFlush(stored);
            delivery.refreshFrom(stored);
            return true;
        });
        return Boolean.TRUE.equals(won);
    }

    @Override
    public void requireOwned(Claim claim) {
        transaction.executeWithoutResult(status -> {
            EnrollmentEventDelivery row = repository.lockById(claim.id()).orElse(null);
            if (row == null || row.getStatus() != DeliveryStatus.PROCESSING
                    || row.getAttempts() != claim.attempts()
                    || !Objects.equals(row.getClaimedAt(), claim.claimedAt())) {
                throw new DependencyUnavailableException("DELIVERY_CLAIM_LOST");
            }
        });
    }

    @Override
    public boolean finish(Claim claim, DeliveryStatus status, String code, Instant now) {
        if (status != DeliveryStatus.SENT && status != DeliveryStatus.SKIPPED && status != DeliveryStatus.FAILED) {
            throw new IllegalArgumentException("Invalid delivery completion status");
        }
        return Boolean.TRUE.equals(transaction.execute(transactionStatus -> repository.finishIfOwned(
                claim.id(), claim.attempts(), claim.claimedAt(), status.name(), code,
                status == DeliveryStatus.SENT ? now : null, now) == 1));
    }
}
