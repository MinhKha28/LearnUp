package com.learnup.notification.enrollment;

import com.learnup.notification.client.CourseDirectory;
import com.learnup.notification.client.Recipient;
import com.learnup.notification.client.RecipientDirectory;
import com.learnup.notification.entity.DeliveryChannel;
import com.learnup.notification.entity.DeliveryStatus;
import com.learnup.notification.repository.EnrollmentEventDeliveryRepository;
import com.learnup.notification.repository.NotificationRepository;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.domain.Pageable;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** Documents the current container-wide pause, including an unrelated partition. */
@SpringBootTest(properties = {
        "learnup.enrollment-events.enabled=true",
        "learnup.enrollment-events.topic=test.claim-pause-scope",
        "learnup.enrollment-events.peer-review-topic=test.claim-pause-peer",
        "learnup.enrollment-events.retry-attempts=3",
        "learnup.enrollment-events.retry-initial-backoff=100ms",
        "learnup.enrollment-events.retry-max-backoff=200ms",
        "learnup.enrollment-events.claim-lease=4s",
        "spring.kafka.consumer.group-id=notification-claim-pause-scope",
        "spring.kafka.consumer.properties.max.poll.interval.ms=2000",
        "spring.kafka.listener.poll-timeout=100ms",
        "spring.datasource.url=jdbc:h2:mem:claim_pause_scope;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
        "spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate"
})
@EmbeddedKafka(partitions = 2, topics = {
        "test.claim-pause-scope", "test.claim-pause-scope.DLT", "test.claim-pause-peer"
}, bootstrapServersProperty = "spring.kafka.bootstrap-servers")
@ActiveProfiles("test")
@DirtiesContext
class EnrollmentClaimPauseScopeKafkaTest {
    private static final String TOPIC = "test.claim-pause-scope";
    private static final Duration BUSY_DELAY = Duration.ofMillis(4100);

    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired KafkaListenerEndpointRegistry registry;
    @Autowired EnrollmentEventParser parser;
    @Autowired JpaDeliveryLedger ledger;
    @Autowired EnrollmentEventDeliveryRepository deliveries;
    @Autowired NotificationRepository notifications;
    @MockBean RecipientDirectory recipients;
    @MockBean CourseDirectory courses;

    @Test
    void liveForeignClaimPausesNormalRecordOnAnotherPartition() throws Exception {
        var container = registry.getListenerContainer(EnrollmentEventListener.LISTENER_ID);
        assertThat(container).isNotNull();
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(container.getAssignedPartitions()).contains(
                        new TopicPartition(TOPIC, 0), new TopicPartition(TOPIC, 1)));
        when(courses.nameOf(any(), any())).thenReturn(Optional.of("Pause fixture"));
        when(recipients.find(any(), any())).thenAnswer(call -> Optional.of(
                new Recipient(call.getArgument(1), "Fixture", "fixture@example.com", "Active")));

        Fixture busy = fixture();
        Fixture normal = fixture();
        // This real ledger owner is live at the first attempt and expires during the pause.
        Instant claimedAt = Instant.now();
        for (DeliveryChannel channel : DeliveryChannel.values()) {
            var row = ledger.open(busy.event(), busy.event().learnerId(), channel, claimedAt);
            assertThat(ledger.claim(row, claimedAt)).isTrue();
        }
        kafka.send(TOPIC, 0, busy.key(), busy.body()).get();
        await().pollInterval(Duration.ofMillis(10)).atMost(Duration.ofSeconds(3))
                .until(container::isContainerPaused);
        long pauseObservedAt = System.nanoTime();
        long normalProducedAt = System.nanoTime();
        kafka.send(TOPIC, 1, normal.key(), normal.body()).get();

        // Observe the database throughout the pause, rather than only after both records finish.
        AtomicBoolean deliveredDuringPause = new AtomicBoolean();
        AtomicLong normalDeliveredAt = new AtomicLong();
        AtomicLong resumeObservedAt = new AtomicLong();
        await().pollInterval(Duration.ofMillis(10)).atMost(Duration.ofSeconds(15)).until(() -> {
            boolean paused = container.isContainerPaused();
            if (!paused) resumeObservedAt.compareAndSet(0, System.nanoTime());
            if (noticeCount(normal.event().learnerId()) == 1) {
                normalDeliveredAt.compareAndSet(0, System.nanoTime());
                if (paused) deliveredDuringPause.set(true);
            }
            return resumeObservedAt.get() != 0 && normalDeliveredAt.get() != 0;
        });
        Duration normalDelay = Duration.ofNanos(normalDeliveredAt.get() - normalProducedAt);
        Duration observedPause = Duration.ofNanos(resumeObservedAt.get() - pauseObservedAt);
        assertThat(deliveredDuringPause).isFalse();
        assertThat(observedPause).isGreaterThan(Duration.ofSeconds(3));
        assertThat(normalDelay).isGreaterThan(Duration.ofSeconds(3));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(noticeCount(busy.event().learnerId())).isEqualTo(1);
            assertThat(deliveries.findByEventId(busy.event().eventId())).hasSize(2)
                    .allSatisfy(row -> assertThat(row.getStatus()).isEqualTo(DeliveryStatus.SENT));
            assertThat(deliveries.findByEventId(normal.event().eventId())).hasSize(2)
                    .allSatisfy(row -> assertThat(row.getStatus()).isEqualTo(DeliveryStatus.SENT));
        });
        System.out.printf("PAUSE_SCOPE busyDelayMs=%d observedPauseMs=%d normalDeliveryDelayMs=%d deliveredDuringPause=%s%n",
                BUSY_DELAY.toMillis(), observedPause.toMillis(), normalDelay.toMillis(), deliveredDuringPause.get());
    }

    private long noticeCount(UUID learner) {
        return notifications.findByRecipientUserIdOrderByCreatedAtDesc(learner, Pageable.unpaged()).getTotalElements();
    }

    private Fixture fixture() {
        String key = UUID.randomUUID().toString();
        String body = """
                {"eventId":"%s","eventType":"EnrollmentAssigned","version":1,"occurredAt":"%s",
                 "organizationId":"%s","producer":"learning-service","data":{"enrollmentId":"%s",
                 "learnerId":"%s","courseId":"%s","kind":"CREATE","dueAt":"2026-12-01T00:00:00Z"}}
                """.formatted(UUID.randomUUID(), Instant.now().minusSeconds(1), UUID.randomUUID(), key,
                UUID.randomUUID(), UUID.randomUUID());
        return new Fixture(key, body, parser.parse(body).orElseThrow());
    }

    private record Fixture(String key, String body, EnrollmentEvent event) {}
}
