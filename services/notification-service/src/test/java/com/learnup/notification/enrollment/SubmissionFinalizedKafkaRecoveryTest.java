package com.learnup.notification.enrollment;

import com.learnup.notification.client.RecipientDirectory;
import com.learnup.notification.dto.CreateNotificationRequest;
import com.learnup.notification.repository.EnrollmentEventDeliveryRepository;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaZKBroker;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "learnup.submission-finalized.enabled=true",
        "learnup.submission-finalized.topic=test.submission-recovery",
        "learnup.submission-finalized.group-id=submission-finalized-recovery",
        "learnup.submission-finalized.start-retry-ms=200",
        "learnup.frontend-base-url=https://learnup.example",
        "learnup.enrollment-events.enabled=false", "learnup.course-events.enabled=false",
        "spring.kafka.admin.auto-create=false",
        "spring.datasource.url=jdbc:h2:mem:submission_recovery;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
        "spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate"
})
@ActiveProfiles("test")
@DirtiesContext
class SubmissionFinalizedKafkaRecoveryTest {
    private static final int PORT = LateBrokerPort.availablePort();

    @DynamicPropertySource static void brokerAddress(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", () -> "127.0.0.1:" + PORT);
    }

    @Autowired TestRestTemplate http;
    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired EnrollmentEventDeliveryRepository deliveries;
    @Autowired KafkaListenerEndpointRegistry registry;
    @Autowired ThreadPoolTaskScheduler taskScheduler;
    @MockBean RecipientDirectory recipients;

    @Test void apiStartsWithoutKafkaAndConsumerRecoversWhenBrokerAppears() throws Throwable {
        when(recipients.find(any(), any())).thenReturn(Optional.empty());
        var event = SubmissionFinalizedEventParserTest.event();
        var headers = new HttpHeaders();
        headers.set("X-Internal-Key", "notification-test-only-internal-key-32bytes");
        var response = http.postForEntity("/api/v1/notifications/send", new HttpEntity<>(
                new CreateNotificationRequest(event.organizationId(), event.learnerId(), "Title", "Body",
                        "INFO", "IN_APP", null), headers), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        var broker = new EmbeddedKafkaZKBroker(1, false, 1, "test.submission-recovery", "test.submission-recovery.DLT");
        broker.kafkaPorts(PORT);
        boolean brokerStarted = false;
        Throwable primaryFailure = null;
        try {
            broker.brokerProperty("auto.create.topics.enable", "false");
            broker.afterPropertiesSet();
            brokerStarted = true;
            kafka.send("test.submission-recovery", event.learnerId().toString(),
                    SubmissionFinalizedEventParserTest.envelope(event).toString()).get(15, TimeUnit.SECONDS);
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                    assertThat(deliveries.findByEventId(event.eventId())).hasSize(2).allSatisfy(row ->
                            assertThat(row.getStatus().isFinal()).isTrue()));
        } catch (Throwable failure) {
            primaryFailure = failure;
            throw failure;
        } finally {
            Throwable teardownFailure = null;
            try {
                if (brokerStarted) {
                    stopListenerAndAssertCommittedOffsets();
                }
            } catch (Throwable failure) {
                teardownFailure = failure;
            }
            try {
                broker.destroy();
            } catch (Throwable failure) {
                if (teardownFailure == null) {
                    teardownFailure = failure;
                } else {
                    teardownFailure.addSuppressed(failure);
                }
            }
            if (teardownFailure != null) {
                if (primaryFailure != null) {
                    primaryFailure.addSuppressed(teardownFailure);
                } else {
                    throw teardownFailure;
                }
            }
        }
    }

    private void stopListenerAndAssertCommittedOffsets() throws Exception {
        // Finish any in-flight starter invocation and cancel future invocations before stopping.
        var scheduler = taskScheduler.getScheduledThreadPoolExecutor();
        // shutdown() stops all @Scheduled tasks in this application context.
        // This is safe because this class has a single test and @DirtiesContext
        // discards the context after the class.
        // The sequential bounded waits below allow up to 20 + 20 + 10 + 10 s in total;
        // a timeout skips the remaining waits.
        // Admin close and embedded broker shutdown have no deadline,
        // so teardown has no overall deadline.
        scheduler.shutdown();
        assertThat(scheduler.awaitTermination(20, TimeUnit.SECONDS))
                .as("scheduled starter has terminated before listener stop").isTrue();

        var listener = registry.getListenerContainer(SubmissionFinalizedEventListener.LISTENER_ID);
        assertThat(listener).isNotNull();
        var stopped = new CountDownLatch(1);
        listener.stop(stopped::countDown);
        assertThat(stopped.await(20, TimeUnit.SECONDS))
                .as("listener stop callback completed while the broker is available").isTrue();
        assertThat(listener.isRunning()).isFalse();

        var partition = new TopicPartition("test.submission-recovery", 0);
        try (var admin = AdminClient.create(Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, "127.0.0.1:" + PORT,
                AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 10000,
                AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 10000))) {
            var endOffset = admin.listOffsets(Map.of(partition, OffsetSpec.latest()))
                    .partitionResult(partition).get(10, TimeUnit.SECONDS).offset();
            assertThat(endOffset).as("test record exists in the single-partition topic").isEqualTo(1);
            var committed = admin.listConsumerGroupOffsets("submission-finalized-recovery")
                    .partitionsToOffsetAndMetadata().get(10, TimeUnit.SECONDS);
            assertThat(committed).containsKey(partition);
            assertThat(committed.get(partition).offset())
                    .as("stopped listener committed through the topic end before broker teardown")
                    .isEqualTo(endOffset);
        }
    }
}
