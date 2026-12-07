package com.learnup.notification.enrollment;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.learnup.notification.client.CourseDirectory;
import com.learnup.notification.client.RecipientDirectory;
import com.learnup.notification.entity.DeliveryChannel;
import com.learnup.notification.entity.DeliveryStatus;
import com.learnup.notification.entity.EnrollmentEventDelivery;
import com.learnup.notification.repository.EnrollmentEventDeliveryRepository;
import com.learnup.notification.repository.NotificationRepository;
import com.learnup.notification.service.EmailDeliveryService;
import com.learnup.notification.service.NotificationService;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.RepeatedTest;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Real migrated ledger regression scenarios; H2 in CI and optional PostgreSQL locally. */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false", "learnup.frontend-base-url=https://learnup.example",
        "learnup.enrollment-events.enabled=false", "learnup.course-events.enabled=false",
        "learnup.submission-finalized.enabled=false", "learnup.enrollment-events.claim-lease=2m"
})
@ActiveProfiles("test")
class EnrollmentClaimFencingIntegrationTest {
    private static final int REPETITIONS = 10;
    private static final Instant START = Instant.parse("2026-11-29T02:00:00Z");
    private static final Instant AFTER_LEASE = START.plusSeconds(180);

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = System.getenv("SUBMISSION_FINALIZED_TEST_POSTGRES_URL");
        if (url == null) {
            registry.add("spring.datasource.url", () -> "jdbc:h2:mem:claim_fencing;DB_CLOSE_DELAY=-1;MODE=PostgreSQL");
            return;
        }
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", () -> System.getenv("SUBMISSION_FINALIZED_TEST_POSTGRES_USER"));
        registry.add("spring.datasource.password", () -> System.getenv("SUBMISSION_FINALIZED_TEST_POSTGRES_PASSWORD"));
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @Autowired EnrollmentEventHandler enrollmentHandler;
    @Autowired PeerReviewAssignedHandler peerReviewHandler;
    @SpyBean JpaDeliveryLedger ledger;
    @Autowired EnrollmentEventDeliveryRepository deliveries;
    @Autowired NotificationRepository notifications;
    @Autowired NotificationService notificationService;
    @SpyBean EmailDeliveryService emails;
    @Autowired PlatformTransactionManager manager;
    @Autowired JdbcTemplate jdbc;
    @MockBean Clock clock;
    @MockBean RecipientDirectory recipients;
    @MockBean CourseDirectory courses;

    @BeforeEach
    void setClockAndCheckDatabase() {
        when(clock.instant()).thenReturn(START);
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        if (System.getenv("SUBMISSION_FINALIZED_TEST_POSTGRES_URL") != null) {
            assertThat(jdbc.queryForObject("SELECT version()", String.class)).startsWith("PostgreSQL 16.");
        }
    }

    @RepeatedTest(REPETITIONS)
    void enrollmentLiveClaimMustKeepKafkaRedeliveryRetryable() {
        EnrollmentEvent event = assigned();
        seedLiveClaims(event.eventId(), event.type().wireName(), event.organizationId(),
                event.enrollmentId(), event.learnerId());
        proveLiveClaimMustRetry(event.eventId(), event.learnerId(), () -> enrollmentHandler.handle(event));
    }

    @RepeatedTest(REPETITIONS)
    void peerReviewLiveClaimMustKeepKafkaRedeliveryRetryable() {
        PeerReviewAssignedEvent event = new PeerReviewAssignedEvent(UUID.randomUUID(), START.minusSeconds(30),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "Claim gap fixture", 1, START.plusSeconds(86400));
        seedLiveClaims(event.eventId(), PeerReviewAssignedEvent.WIRE_NAME, event.organizationId(), null,
                event.reviewerId());
        proveLiveClaimMustRetry(event.eventId(), event.reviewerId(), () -> peerReviewHandler.handle(event));
    }

    private void seedLiveClaims(UUID eventId, String type, UUID organization, UUID enrollment, UUID recipient) {
        for (DeliveryChannel channel : DeliveryChannel.values()) {
            EnrollmentEventDelivery row = ledger.open(eventId, type, organization, enrollment, recipient, channel,
                    START.minusSeconds(30), START);
            assertThat(ledger.claim(row, START)).isTrue();
        }
    }

    private void proveLiveClaimMustRetry(UUID eventId, UUID recipient, Runnable redeliver) {
        Throwable outcome = catchThrowable(redeliver::run);
        assertThat(noticeCount(recipient)).isZero();
        verifyNoInteractions(recipients, courses);
        assertProcessing(eventId, START);
        assertThat(outcome).as("live foreign claim must throw so Kafka retries unfinished work")
                .isInstanceOf(DeliveryClaimBusyException.class).hasMessage("DELIVERY_CLAIMED");
    }

    private void assertProcessing(UUID eventId, Instant claimedAt) {
        assertThat(deliveries.findByEventId(eventId)).hasSize(2).allSatisfy(row -> {
            assertThat(row.getStatus()).isEqualTo(DeliveryStatus.PROCESSING);
            assertThat(row.getClaimedAt()).isEqualTo(claimedAt);
            assertThat(row.getAttempts()).isEqualTo(1);
        });
    }

    @RepeatedTest(REPETITIONS)
    void staleCompletionMustNotCreateASecondNoticeOrRewindTheAttempt() {
        Takeover takeover = completeWithWorkerB();
        when(clock.instant()).thenReturn(AFTER_LEASE.plusSeconds(1));
        Throwable outcome = catchThrowable(() -> channels().sendInApp(takeover.event().organizationId(),
                takeover.event().learnerId(), takeover.workerA(), message()));
        EnrollmentEventDelivery stored = deliveries.findById(takeover.workerA().getId()).orElseThrow();
        long count = noticeCount(takeover.event().learnerId());
        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(stored.getStatus()).as("worker B final status").isEqualTo(DeliveryStatus.SENT);
        softly.assertThat(stored.getAttempts()).as("worker B attempt must survive stale completion").isEqualTo(2);
        softly.assertThat(count).as("stale worker must not insert a second in-app notice").isEqualTo(1);
        softly.assertThat(outcome).isInstanceOf(DependencyUnavailableException.class).hasMessage("DELIVERY_CLAIM_LOST");
        softly.assertAll();
    }

    @RepeatedTest(REPETITIONS)
    void staleFailureMustNotOverwriteWorkerBSentState() {
        Takeover takeover = completeWithWorkerB();
        when(clock.instant()).thenReturn(AFTER_LEASE.plusSeconds(1));
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() ->
                channels().fail(List.of(takeover.workerA()), "STALE_WORKER_FAILED"))).isNull();
        EnrollmentEventDelivery stored = deliveries.findById(takeover.workerA().getId()).orElseThrow();
        long count = noticeCount(takeover.event().learnerId());
        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(stored.getStatus()).as("stale failure must preserve worker B SENT").isEqualTo(DeliveryStatus.SENT);
        softly.assertThat(stored.getAttempts()).as("worker B attempt must survive stale failure").isEqualTo(2);
        softly.assertThat(count).as("worker B notice remains unique").isEqualTo(1);
        softly.assertAll();
    }

    private Takeover completeWithWorkerB() {
        EnrollmentEvent event = assigned();
        EnrollmentEventDelivery workerA = ledger.open(event, event.learnerId(), DeliveryChannel.IN_APP, START);
        assertThat(ledger.claim(workerA, START)).isTrue();
        EnrollmentEventDelivery workerB = ledger.open(event, event.learnerId(), DeliveryChannel.IN_APP, START);
        assertThat(workerA).isNotSameAs(workerB);
        assertThatThrownBy(() -> ledger.claim(workerB, START.plusSeconds(60)))
                .isInstanceOf(DeliveryClaimBusyException.class);
        when(clock.instant()).thenReturn(AFTER_LEASE);
        assertThat(ledger.claim(workerB, AFTER_LEASE)).isTrue();
        assertThat(workerB.getAttempts()).isEqualTo(2);
        assertThat(channels().sendInApp(event.organizationId(), event.learnerId(), workerB, message())).isTrue();
        assertThat(deliveries.findById(workerB.getId()).orElseThrow().getStatus()).isEqualTo(DeliveryStatus.SENT);
        assertThat(noticeCount(event.learnerId())).isEqualTo(1);
        return new Takeover(event, workerA);
    }

    @Test
    void partialChannelConflictReleasesTheFirstClaim() {
        EnrollmentEvent event = assigned();
        EnrollmentEventDelivery email = ledger.open(event, event.learnerId(), DeliveryChannel.EMAIL, START);
        assertThat(ledger.claim(email, START)).isTrue();
        assertThatThrownBy(() -> enrollmentHandler.handle(event))
                .isInstanceOf(DeliveryClaimBusyException.class);
        assertThat(deliveries.findByEventId(event.eventId())).allSatisfy(row -> {
            if (row.getChannel() == DeliveryChannel.EMAIL) {
                assertThat(row.getStatus()).isEqualTo(DeliveryStatus.PROCESSING);
                assertThat(row.getClaimedAt()).isEqualTo(START);
            } else {
                assertThat(row.getStatus()).isEqualTo(DeliveryStatus.FAILED);
                assertThat(row.getLastError()).isEqualTo("INTERRUPTED");
                assertThat(row.getClaimedAt()).isNull();
            }
        });
    }

    @Test
    void staleSkipAndReleaseDoNotChangeTheNewOwner() {
        Takeover takeover = completeWithWorkerB();
        channels().skip(List.of(takeover.workerA()), "STALE_SKIP");
        channels().releaseUnfinished(List.of(takeover.workerA()));
        EnrollmentEventDelivery stored = deliveries.findById(takeover.workerA().getId()).orElseThrow();
        assertThat(stored.getStatus()).isEqualTo(DeliveryStatus.SENT);
        assertThat(stored.getAttempts()).isEqualTo(2);
        assertThat(noticeCount(takeover.event().learnerId())).isEqualTo(1);
    }

    @Test
    void noticeInsertRollsBackWhenCompletionFenceReturnsZero() {
        EnrollmentEvent event = assigned();
        EnrollmentEventDelivery row = ledger.open(event, event.learnerId(), DeliveryChannel.IN_APP, START);
        assertThat(ledger.claim(row, START)).isTrue();
        doReturn(false).when(ledger).finish(any(),
                eq(DeliveryStatus.SENT), isNull(),
                any());
        assertThatThrownBy(() -> channels().sendInApp(event.organizationId(),
                event.learnerId(), row, message())).hasMessage("DELIVERY_CLAIM_LOST");
        assertThat(noticeCount(event.learnerId())).isZero();
    }

    @Test
    void claimTokenMatchesDatabaseMicrosecondPrecision() {
        EnrollmentEvent event = assigned();
        EnrollmentEventDelivery row = ledger.open(event, event.learnerId(), DeliveryChannel.IN_APP, START);
        assertThat(ledger.claim(row, START.plusNanos(123456789))).isTrue();
        EnrollmentEventDelivery stored = deliveries.findById(row.getId()).orElseThrow();
        assertThat(row.getClaimedAt()).isEqualTo(START.plusNanos(123456000));
        assertThat(stored.getClaimedAt()).isEqualTo(row.getClaimedAt());
        assertThat(ledger.finish(DeliveryLedger.Claim.of(row), DeliveryStatus.SENT, null, START.plusSeconds(1))).isTrue();
    }
    @Test
    void peerReviewPartialClaimConflictReleasesTheFirstChannel() {
        PeerReviewAssignedEvent event = new PeerReviewAssignedEvent(UUID.randomUUID(), START.minusSeconds(30),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "Claim fixture", 1, START.plusSeconds(86400));
        EnrollmentEventDelivery email = ledger.open(event.eventId(), PeerReviewAssignedEvent.WIRE_NAME,
                event.organizationId(), null, event.reviewerId(), DeliveryChannel.EMAIL, event.occurredAt(), START);
        assertThat(ledger.claim(email, START)).isTrue();
        assertThatThrownBy(() -> peerReviewHandler.handle(event)).isInstanceOf(DeliveryClaimBusyException.class);
        assertThat(deliveries.findByEventId(event.eventId())).hasSize(2).allSatisfy(row -> {
            if (row.getChannel() == DeliveryChannel.EMAIL) {
                assertThat(row.getStatus()).isEqualTo(DeliveryStatus.PROCESSING);
                assertThat(row.getClaimedAt()).isEqualTo(START);
            } else {
                assertThat(row.getStatus()).isEqualTo(DeliveryStatus.FAILED);
                assertThat(row.getLastError()).isEqualTo("INTERRUPTED");
            }
        });
    }

    @Test
    void emailCompletionLostAfterSendIsRetryableAndCannotOverwriteTheNewOwner() {
        EnrollmentEvent event = assigned();
        EnrollmentEventDelivery stale = ledger.open(event, event.learnerId(), DeliveryChannel.EMAIL, START);
        assertThat(ledger.claim(stale, START)).isTrue();
        org.mockito.Mockito.doAnswer(call -> {
            EnrollmentEventDelivery newer = ledger.open(event, event.learnerId(), DeliveryChannel.EMAIL, AFTER_LEASE);
            assertThat(ledger.claim(newer, AFTER_LEASE)).isTrue();
            assertThat(ledger.finish(DeliveryLedger.Claim.of(newer), DeliveryStatus.SENT, null, AFTER_LEASE)).isTrue();
            var response = new com.learnup.notification.dto.EmailLogResponse();
            response.setStatus("SIMULATED");
            return response;
        }).when(emails).sendEmail(any());
        assertThatThrownBy(() -> channels().sendEmail(stale,
                new com.learnup.notification.client.Recipient(event.learnerId(), "Fixture", "fixture@example.test", "Active"),
                message())).isInstanceOf(DependencyUnavailableException.class).hasMessage("DELIVERY_CLAIM_LOST");
        EnrollmentEventDelivery stored = deliveries.findById(stale.getId()).orElseThrow();
        assertThat(stored.getStatus()).isEqualTo(DeliveryStatus.SENT);
        assertThat(stored.getAttempts()).isEqualTo(2);
    }
    @Test
    void emailClaimLostBeforeSendDoesNotInvokeEmailOrChangeTheNewOwner() {
        EnrollmentEvent event = assigned();
        EnrollmentEventDelivery workerA = ledger.open(event, event.learnerId(), DeliveryChannel.EMAIL, START);
        assertThat(ledger.claim(workerA, START)).isTrue();
        EnrollmentEventDelivery workerB = ledger.open(event, event.learnerId(), DeliveryChannel.EMAIL, AFTER_LEASE);
        assertThat(workerA).isNotSameAs(workerB);
        assertThat(workerA.getId()).isEqualTo(workerB.getId());
        assertThat(ledger.claim(workerB, AFTER_LEASE)).isTrue();
        assertThat(workerB.getAttempts()).isEqualTo(2);
        assertThat(workerB.getClaimedAt()).isEqualTo(AFTER_LEASE);
        when(clock.instant()).thenReturn(AFTER_LEASE.plusSeconds(1));

        Throwable outcome = catchThrowable(() -> channels().sendEmail(workerA,
                new com.learnup.notification.client.Recipient(event.learnerId(), "Fixture", "fixture@example.test", "Active"),
                message()));

        EnrollmentEventDelivery stored = deliveries.findById(workerB.getId()).orElseThrow();
        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(outcome).isInstanceOf(DependencyUnavailableException.class).hasMessage("DELIVERY_CLAIM_LOST");
        softly.assertThat(stored.getAttempts()).as("worker B attempt survives stale delivery").isEqualTo(workerB.getAttempts());
        softly.assertThat(stored.getClaimedAt()).as("worker B claim time survives stale delivery").isEqualTo(workerB.getClaimedAt());
        softly.assertThat(stored.getStatus()).as("worker B remains the processing owner").isEqualTo(DeliveryStatus.PROCESSING);
        softly.assertAll();
        verifyNoInteractions(emails);
    }

    @Test
    void busyClaimLogsOnlyStoredEventIdAndChannel() {
        EnrollmentEvent event = assigned();
        EnrollmentEventDelivery row = ledger.open(event, event.learnerId(), DeliveryChannel.EMAIL, START);
        assertThat(ledger.claim(row, START)).isTrue();
        Logger logger = (Logger) LoggerFactory.getLogger(JpaDeliveryLedger.class);
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        logger.addAppender(captured);
        try {
            assertThatThrownBy(() -> ledger.claim(row, START.plusSeconds(60)))
                    .isInstanceOf(DeliveryClaimBusyException.class);
            assertThat(captured.list).singleElement().satisfies(entry -> {
                assertThat(entry.getLevel()).isEqualTo(Level.INFO);
                assertThat(entry.getFormattedMessage()).isEqualTo(
                        "event=enrollment_delivery_claim_busy reason=DELIVERY_CLAIMED event_id="
                                + event.eventId() + " channel=EMAIL");
                assertThat(entry.getFormattedMessage()).doesNotContain("fixture@example.test");
            });
        } finally {
            logger.detachAppender(captured);
            captured.stop();
        }
    }

    private ChannelDelivery channels() {
        return new ChannelDelivery(ledger, notificationService, emails, new TransactionTemplate(manager), clock);
    }

    private long noticeCount(UUID recipient) {
        return notifications.findByRecipientUserIdOrderByCreatedAtDesc(recipient, Pageable.unpaged()).getTotalElements();
    }

    private EnrollmentMessage message() {
        return new EnrollmentMessage("Claim gap fixture", "Claim gap fixture", "ENROLLMENT_ASSIGNED",
                "Claim gap fixture", "<p>Claim gap fixture</p>", "{}");
    }

    private EnrollmentEvent assigned() {
        return new EnrollmentEvent(UUID.randomUUID(), EnrollmentEventType.ASSIGNED, START.minusSeconds(30),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), AssignmentKind.CREATE,
                START.plusSeconds(86400), null, null, null);
    }

    private record Takeover(EnrollmentEvent event, EnrollmentEventDelivery workerA) {}
}
