package com.learnup.notification.enrollment;

import com.learnup.notification.client.CourseDirectory;
import com.learnup.notification.client.Recipient;
import com.learnup.notification.client.RecipientDirectory;
import com.learnup.notification.entity.DeliveryChannel;
import com.learnup.notification.entity.DeliveryStatus;
import com.learnup.notification.entity.EnrollmentEventDelivery;
import com.learnup.notification.repository.EnrollmentEventDeliveryRepository;
import com.learnup.notification.repository.NotificationRepository;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.data.domain.Pageable;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/** A claim pause exceeds max.poll.interval, while the paused container keeps its group membership. */
@SpringBootTest(properties = {
        "learnup.enrollment-events.enabled=true",
        "learnup.enrollment-events.topic=test.claim-events",
        "learnup.enrollment-events.peer-review-topic=test.claim-peer-events",
        "learnup.enrollment-events.retry-attempts=3",
        "learnup.enrollment-events.retry-initial-backoff=100ms",
        "learnup.enrollment-events.retry-max-backoff=200ms",
        "learnup.enrollment-events.claim-lease=4s",
        "spring.kafka.consumer.group-id=notification-claim-test",
        "spring.kafka.consumer.properties.max.poll.interval.ms=2000",
        "spring.kafka.listener.poll-timeout=100ms",
        "spring.datasource.url=jdbc:h2:mem:claim_kafka;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
        "spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate"
})
@EmbeddedKafka(partitions = 1, topics = {"test.claim-events", "test.claim-events.DLT", "test.claim-peer-events"},
        bootstrapServersProperty = "spring.kafka.bootstrap-servers")
@ActiveProfiles("test")
@DirtiesContext
class EnrollmentClaimKafkaTest {
    private static final String TOPIC = "test.claim-events";
    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired EmbeddedKafkaBroker broker;
    @Autowired EnrollmentEventDeliveryRepository deliveries;
    @Autowired NotificationRepository notifications;
    @Autowired EnrollmentEventParser parser;
    @Autowired KafkaListenerEndpointRegistry registry;
    @SpyBean JpaDeliveryLedger ledger;
    @MockBean RecipientDirectory recipients;
    @MockBean CourseDirectory courses;
    private Consumer<String, String> deadLetters;

    @BeforeEach
    void setUp() {
        await().atMost(Duration.ofSeconds(30)).until(() -> {
            var assigned = registry.getListenerContainer(EnrollmentEventListener.LISTENER_ID).getAssignedPartitions();
            return assigned != null && assigned.size() == 2;
        });
        when(courses.nameOf(any(), any())).thenReturn(Optional.of("Claim fixture"));
        Map<String, Object> props = KafkaTestUtils.consumerProps("claim-dlt-" + UUID.randomUUID(), "true", broker);
        props.put("auto.offset.reset", "earliest");
        deadLetters = new DefaultKafkaConsumerFactory<>(props, new StringDeserializer(), new StringDeserializer())
                .createConsumer();
        broker.consumeFromAnEmbeddedTopic(deadLetters, "test.claim-events.DLT");
    }

    @AfterEach
    void tearDown() {
        deadLetters.close();
    }

    @Test
    void busyClaimIsRetriedAfterExpiryAndProducesOneNoticeWithoutDlt() throws Exception {
        Fixture fixture = fixture();
        List<Long> busyTimes = new CopyOnWriteArrayList<>();
        doAnswer(call -> {
            try {
                return call.callRealMethod();
            } catch (DeliveryClaimBusyException busy) {
                busyTimes.add(System.nanoTime());
                throw busy;
            }
        }).when(ledger).claim(any(), any());
        seed(fixture.event(), Instant.now());
        String memberBeforePause = groupMemberId();
        kafka.send(TOPIC, fixture.key(), fixture.body()).get();
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(deliveries.findByEventId(fixture.event().eventId())).hasSize(2)
                        .allSatisfy(row -> {
                            assertThat(row.getStatus()).isEqualTo(DeliveryStatus.SENT);
                            assertThat(row.getAttempts()).isEqualTo(2);
                        }));
        assertThat(busyTimes).hasSize(1);
        assertThat(groupMemberId()).as("pause must keep polling without leaving the group").isEqualTo(memberBeforePause);
        assertThat(noticeCount(fixture.event().learnerId())).isEqualTo(1);
        assertThat(deadLettersFor(fixture.key(), Duration.ofSeconds(1))).isEmpty();
        // A second event proves the consumer remains usable after a pause longer than max.poll.interval.
        Fixture next = fixture();
        kafka.send(TOPIC, next.key(), next.body()).get();
        await().atMost(Duration.ofSeconds(10)).until(() -> noticeCount(next.event().learnerId()) == 1);
    }

    @Test
    void claimThatNeverFreesReachesDltAfterBoundedLeaseAwareRetries() throws Exception {
        Fixture fixture = fixture();
        // The fixed fixture owner remains live throughout this bounded test, without a renewal thread.
        seed(fixture.event(), Instant.now().plusSeconds(60));
        List<Long> calls = new CopyOnWriteArrayList<>();
        doAnswer(call -> {
            calls.add(System.nanoTime());
            return call.callRealMethod();
        }).when(ledger).claim(any(), any());
        kafka.send(TOPIC, fixture.key(), fixture.body()).get();
        assertThat(deadLettersFor(fixture.key(), Duration.ofSeconds(25))).hasSize(1);
        assertThat(calls).hasSize(3);
        assertThat(Duration.ofNanos(calls.get(1) - calls.get(0))).isGreaterThanOrEqualTo(Duration.ofMillis(4100));
        assertThat(Duration.ofNanos(calls.get(2) - calls.get(1))).isGreaterThanOrEqualTo(Duration.ofMillis(4100));
        assertThat(noticeCount(fixture.event().learnerId())).isZero();
        assertThat(deliveries.findByEventId(fixture.event().eventId())).allSatisfy(row ->
                assertThat(row.getStatus()).isEqualTo(DeliveryStatus.PROCESSING));
    }

    @Test
    void ordinaryFailureKeepsThreeAttemptsAndTheOriginalExponentialBackoff() throws Exception {
        Fixture fixture = fixture();
        List<Long> calls = new CopyOnWriteArrayList<>();
        when(recipients.find(any(), any())).thenAnswer(call -> {
            calls.add(System.nanoTime());
            throw new DependencyUnavailableException("TENANT_UNAVAILABLE");
        });
        kafka.send(TOPIC, fixture.key(), fixture.body()).get();
        assertThat(deadLettersFor(fixture.key(), Duration.ofSeconds(15))).hasSize(1);
        assertThat(calls).hasSize(3);
        assertThat(Duration.ofNanos(calls.get(1) - calls.get(0))).isGreaterThanOrEqualTo(Duration.ofMillis(100));
        assertThat(Duration.ofNanos(calls.get(2) - calls.get(1))).isGreaterThanOrEqualTo(Duration.ofMillis(200));
        assertThat(Duration.ofNanos(calls.get(2) - calls.get(0))).isLessThan(Duration.ofSeconds(4));
        assertThat(deliveries.findByEventId(fixture.event().eventId())).hasSize(2).allSatisfy(row -> {
            assertThat(row.getStatus()).isEqualTo(DeliveryStatus.FAILED);
            assertThat(row.getAttempts()).isEqualTo(3);
        });
    }

    private String groupMemberId() throws Exception {
        try (var admin = org.apache.kafka.clients.admin.AdminClient.create(
                Map.of("bootstrap.servers", broker.getBrokersAsString()))) {
            var group = admin.describeConsumerGroups(List.of("notification-claim-test"))
                    .all().get().get("notification-claim-test");
            assertThat(group.members()).hasSize(1);
            return group.members().iterator().next().consumerId();
        }
    }

    private void seed(EnrollmentEvent event, Instant claimedAt) {
        for (DeliveryChannel channel : DeliveryChannel.values()) {
            EnrollmentEventDelivery row = ledger.open(event, event.learnerId(), channel, Instant.now());
            assertThat(ledger.claim(row, claimedAt)).isTrue();
        }
    }

    private long noticeCount(UUID learner) {
        return notifications.findByRecipientUserIdOrderByCreatedAtDesc(learner, Pageable.unpaged()).getTotalElements();
    }

    private List<ConsumerRecord<String, String>> deadLettersFor(String key, Duration timeout) {
        List<ConsumerRecord<String, String>> found = new ArrayList<>();
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline && found.isEmpty()) {
            deadLetters.poll(Duration.ofMillis(100)).forEach(record -> {
                if (key.equals(record.key())) found.add(record);
            });
        }
        return found;
    }

    private Fixture fixture() {
        UUID learner = UUID.randomUUID();
        String key = UUID.randomUUID().toString();
        when(recipients.find(any(), any())).thenReturn(Optional.of(new Recipient(learner, "Fixture", "fixture@example.com", "Active")));
        String body = """
                {"eventId":"%s","eventType":"EnrollmentAssigned","version":1,"occurredAt":"%s",
                 "organizationId":"%s","producer":"learning-service","data":{"enrollmentId":"%s",
                 "learnerId":"%s","courseId":"%s","kind":"CREATE","dueAt":"2026-12-01T00:00:00Z"}}
                """.formatted(UUID.randomUUID(), Instant.now().minusSeconds(1), UUID.randomUUID(), key,
                learner, UUID.randomUUID());
        return new Fixture(key, body, parser.parse(body).orElseThrow());
    }

    private record Fixture(String key, String body, EnrollmentEvent event) {}
}
