package com.learnup.notification.enrollment;

import com.learnup.notification.client.CourseDirectory;
import com.learnup.notification.client.Recipient;
import com.learnup.notification.client.RecipientDirectory;
import com.learnup.notification.entity.DeliveryStatus;
import com.learnup.notification.repository.EnrollmentEventDeliveryRepository;
import com.learnup.notification.service.NotificationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaZKBroker;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;

@SpringBootTest(properties = {
        "learnup.enrollment-events.enabled=true", "learnup.enrollment-events.topic=test.late-enrollment",
        "learnup.enrollment-events.peer-review-topic=test.late-peer", "learnup.enrollment-events.start-retry-interval=100ms",
        "learnup.enrollment-events.retry-attempts=10", "learnup.enrollment-events.retry-initial-backoff=1s",
        "learnup.enrollment-events.retry-max-backoff=1s", "spring.kafka.admin.auto-create=false",
        "learnup.submission-finalized.enabled=false", "learnup.course-events.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:enrollment_late_broker;DB_CLOSE_DELAY=-1;MODE=PostgreSQL"
})
@ActiveProfiles("test")
@DirtiesContext
class EnrollmentUnavailableDependenciesKafkaTest {
    private static final String TOPIC = "test.late-enrollment";
    private static final int PORT = availablePort();
    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired KafkaListenerEndpointRegistry registry;
    @Autowired EnrollmentEventDeliveryRepository deliveries;
    @Autowired NotificationService notifications;
    @MockBean RecipientDirectory recipients;
    @MockBean CourseDirectory courses;

    @DynamicPropertySource
    static void brokerAddress(DynamicPropertyRegistry properties) {
        properties.add("spring.kafka.bootstrap-servers", () -> "127.0.0.1:" + PORT);
    }

    private static int availablePort() {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("TEST_PORT_UNAVAILABLE", failure);
        }
    }

    @Test
    void startsWithoutKafkaAndDeliversAfterKafkaTenantAndCourseRecover() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID organization = UUID.randomUUID();
        UUID learner = UUID.randomUUID();
        assertThat(notifications.getUnreadCount(learner, organization)).isZero();
        doThrow(new DependencyUnavailableException("TENANT_UNAVAILABLE")).when(recipients).find(any(), any());
        doThrow(new DependencyUnavailableException("COURSE_UNAVAILABLE")).when(courses).nameOf(any(), any());
        var broker = new EmbeddedKafkaZKBroker(1, false, 1, TOPIC, TOPIC + ".DLT", "test.late-peer").kafkaPorts(PORT);
        try {
            broker.brokerProperty("auto.create.topics.enable", "false");
            broker.afterPropertiesSet();
            String body = """
                    {"eventId":"%s","eventType":"EnrollmentAssigned","version":1,"occurredAt":"%s",
                     "organizationId":"%s","producer":"learning-service","data":{"enrollmentId":"%s",
                     "learnerId":"%s","courseId":"%s","kind":"CREATE","dueAt":"2026-12-01T00:00:00Z"}}
                    """.formatted(eventId, Instant.now(), organization, UUID.randomUUID(), learner, UUID.randomUUID());
            kafka.send(TOPIC, learner.toString(), body).get(15, TimeUnit.SECONDS);
            awaitFailure(eventId, "TENANT_UNAVAILABLE");
            doReturn(Optional.of(new Recipient(learner, "Learner", "learner@example.test", "Active")))
                    .when(recipients).find(any(), any());
            awaitFailure(eventId, "COURSE_UNAVAILABLE");
            doReturn(Optional.of("Recovered course")).when(courses).nameOf(any(), any());
            await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                    assertThat(deliveries.findByEventId(eventId)).hasSize(2)
                            .allSatisfy(row -> assertThat(row.getStatus()).isEqualTo(DeliveryStatus.SENT)));
            assertThat(notifications.getUnreadCount(learner, organization)).isEqualTo(1);
        } finally {
            registry.getListenerContainer(EnrollmentEventListener.LISTENER_ID).stop();
            broker.destroy();
        }
    }

    private void awaitFailure(UUID eventId, String code) {
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(deliveries.findByEventId(eventId)).hasSize(2).allSatisfy(row -> {
                    assertThat(row.getStatus()).isEqualTo(DeliveryStatus.FAILED);
                    assertThat(row.getLastError()).isEqualTo(code);
                }));
    }
}
