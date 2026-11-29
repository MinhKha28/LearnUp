package com.learnup.notification.course;

import com.learnup.notification.dto.CreateNotificationRequest;
import com.learnup.notification.dto.EmailLogResponse;
import com.learnup.notification.dto.SendEmailRequest;
import com.learnup.notification.enrollment.DependencyUnavailableException;
import com.learnup.notification.service.EmailDeliveryService;
import com.learnup.notification.service.NotificationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.UUID;

import static com.learnup.notification.course.CourseLedgerMocks.claim;
import static com.learnup.notification.course.CourseLedgerMocks.claims;
import static com.learnup.notification.course.CourseLedgerMocks.obligation;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class CourseSubmittedEventHandlerTest {
    private static final UUID ORG = UUID.fromString("019a0000-0000-7000-8000-000000000002");
    private static final UUID COURSE = UUID.fromString("019a0000-0000-7000-8000-000000000003");
    private static final UUID ORGANIZER = UUID.fromString("019a0000-0000-7000-8000-000000000004");

    private final CourseDeliveryLedger ledger = CourseLedgerMocks.ledger();
    private final NotificationService notifications = mock(NotificationService.class);
    private final EmailDeliveryService emails = mock(EmailDeliveryService.class);

    private CourseSubmittedEvent event() {
        return new CourseSubmittedEvent(UUID.randomUUID(), ORG, COURSE, UUID.randomUUID(),
                "Safety Training", 1, Instant.now().minusSeconds(60), Instant.now().minusSeconds(60));
    }

    private CourseSubmittedEventHandler handler(MockRestServiceServer[] serverOut) {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://tenant.test");
        serverOut[0] = MockRestServiceServer.bindTo(builder).build();
        return new CourseSubmittedEventHandler(builder.build(), ledger, notifications, emails);
    }

    private static EmailLogResponse sent() {
        EmailLogResponse result = new EmailLogResponse();
        result.setStatus("SENT");
        return result;
    }

    @Test
    void createsEmailAndInAppNoticesForTheActiveOrganizer() {
        MockRestServiceServer[] servers = new MockRestServiceServer[1];
        var handler = handler(servers);
        var event = event();

        servers[0].expect(requestTo("http://tenant.test/api/v1/users/internal/organizer"))
                .andRespond(withSuccess("""
                    {"data":{"id":"%s","email":"organizer@example.com"}}
                    """.formatted(ORGANIZER), MediaType.APPLICATION_JSON));
        claims(ledger, CourseDeliveryTable.SUBMISSION, event.eventId(), ORGANIZER, "IN_APP", true);
        claims(ledger, CourseDeliveryTable.SUBMISSION, event.eventId(), ORGANIZER, "EMAIL", true);
        when(emails.sendEmail(any())).thenReturn(sent());

        handler.handle(event);

        verify(notifications).sendNotification(any(CreateNotificationRequest.class));
        verify(emails).sendEmail(any(SendEmailRequest.class));
        verify(ledger).deliverInApp(eq(claim(CourseDeliveryTable.SUBMISSION, "IN_APP")), any());
        verify(ledger).sent(claim(CourseDeliveryTable.SUBMISSION, "EMAIL"));
        servers[0].verify();
    }

    @ParameterizedTest
    @ValueSource(strings = { "\"email\":null,", "\"email\":\"   \",", "" })
    void anOrganizerWithoutAnEmailStillGetsTheInAppNotice(String emailField) {
        MockRestServiceServer[] servers = new MockRestServiceServer[1];
        var handler = handler(servers);
        var event = event();

        servers[0].expect(requestTo("http://tenant.test/api/v1/users/internal/organizer"))
                .andRespond(withSuccess("""
                    {"data":{%s"id":"%s"}}
                    """.formatted(emailField, ORGANIZER), MediaType.APPLICATION_JSON));
        claims(ledger, CourseDeliveryTable.SUBMISSION, event.eventId(), ORGANIZER, "IN_APP", true);
        claims(ledger, CourseDeliveryTable.SUBMISSION, event.eventId(), ORGANIZER, "EMAIL", true);

        assertThatCode(() -> handler.handle(event)).doesNotThrowAnyException();

        verify(ledger).deliverInApp(eq(claim(CourseDeliveryTable.SUBMISSION, "IN_APP")), any());
        verify(notifications).sendNotification(argThat(n -> ORGANIZER.equals(n.getRecipientUserId())));
        verify(ledger).skipped(claim(CourseDeliveryTable.SUBMISSION, "EMAIL"));
        verify(ledger, never()).sent(any());
        verify(ledger, never()).failIfOwned(any(), any());
        verifyNoInteractions(emails);
        servers[0].verify();
    }

    @ParameterizedTest
    @ValueSource(strings = { "{\"data\":null}", "{\"data\":{\"email\":\"organizer@example.com\"}}" })
    void anUnknownOrganizerIsRetriedWithoutClaimingAnyChannel(String body) {
        MockRestServiceServer[] servers = new MockRestServiceServer[1];
        var handler = handler(servers);
        var event = event();

        servers[0].expect(requestTo("http://tenant.test/api/v1/users/internal/organizer"))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> handler.handle(event))
                .isInstanceOfSatisfying(DependencyUnavailableException.class,
                        e -> assertThat(e.code()).isEqualTo("ORGANIZER_UNAVAILABLE"));

        verify(ledger, never()).claim(any(), any());
        verifyNoInteractions(notifications, emails);
        servers[0].verify();
    }

    @Test
    void retriesOnlyTheFailedChannelAndNeverReplaysTheSuccessfulChannel() {
        MockRestServiceServer[] servers = new MockRestServiceServer[1];
        var handler = handler(servers);
        var event = event();

        for (int i = 0; i < 2; i++) {
            servers[0].expect(requestTo("http://tenant.test/api/v1/users/internal/organizer"))
                    .andRespond(withSuccess("""
                        {"data":{"id":"%s","email":"organizer@example.com"}}
                        """.formatted(ORGANIZER), MediaType.APPLICATION_JSON));
        }
        claims(ledger, CourseDeliveryTable.SUBMISSION, event.eventId(), ORGANIZER, "IN_APP", true, false);
        claims(ledger, CourseDeliveryTable.SUBMISSION, event.eventId(), ORGANIZER, "EMAIL", true, true);
        EmailLogResponse failed = new EmailLogResponse();
        failed.setStatus("FAILED");
        when(emails.sendEmail(any())).thenReturn(failed, sent());

        assertThatThrownBy(() -> handler.handle(event))
                .isInstanceOf(DependencyUnavailableException.class);
        handler.handle(event);

        verify(notifications, times(1)).sendNotification(any(CreateNotificationRequest.class));
        verify(emails, times(2)).sendEmail(any(SendEmailRequest.class));
        verify(ledger).failIfOwned(claim(CourseDeliveryTable.SUBMISSION, "EMAIL"), "EMAIL_FAILED");
        servers[0].verify();
    }
}
