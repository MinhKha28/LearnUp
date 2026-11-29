package com.learnup.notification.course;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class CourseSubmittedDeliveryIntegrationTest extends CourseHandlerDeliveryScenarios {
    private CourseSubmittedEvent event;
    private UUID organizer;
    private RestClient tenant;

    @Override
    CourseDeliveryTable table() {
        return CourseDeliveryTable.SUBMISSION;
    }

    @Override
    CourseDeliveryLedger.Obligation newEvent() {
        organizer = UUID.randomUUID();
        event = new CourseSubmittedEvent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "Safety Training", 1, Instant.now().minusSeconds(60), Instant.now().minusSeconds(60));
        tenant = tenantAnswering("\"organizer@example.com\"");
        return new CourseDeliveryLedger.Obligation(event.eventId(), event.organizationId(), event.courseId(),
                event.occurredAt(), organizer, "IN_APP");
    }

    private RestClient tenantAnswering(String emailJson) {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://tenant.test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(ExpectedCount.manyTimes(), requestTo("http://tenant.test/api/v1/users/internal/organizer"))
                .andRespond(withSuccess("""
                    {"data":{"id":"%s","email":%s}}
                    """.formatted(organizer, emailJson), MediaType.APPLICATION_JSON));
        return builder.build();
    }

    @Test
    void anOrganizerWithoutAnEmailGetsTheNoticeAndTheEmailIsSkipped() {
        tenant = tenantAnswering("\"  \"");

        assertThatCode(() -> handle(realLedger)).doesNotThrowAnyException();

        assertThat(notices(organizer)).isEqualTo(1);
        assertThat(status(table(), event.eventId(), organizer, "IN_APP")).isEqualTo("SENT");
        assertThat(status(table(), event.eventId(), organizer, "EMAIL")).isEqualTo("SKIPPED");
        verifyNoInteractions(emails);

        assertThatCode(() -> handle(realLedger)).doesNotThrowAnyException();
        assertThat(notices(organizer)).isEqualTo(1);
    }

    @Override
    void handle(CourseDeliveryLedger ledger) {
        new CourseSubmittedEventHandler(tenant, ledger, notificationService, emails).handle(event);
    }
}
