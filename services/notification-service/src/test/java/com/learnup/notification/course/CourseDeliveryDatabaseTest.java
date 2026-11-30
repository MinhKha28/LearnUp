package com.learnup.notification.course;

import com.learnup.notification.repository.NotificationRepository;
import com.learnup.notification.service.NotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.util.UUID;

import static org.mockito.Mockito.reset;

/**
 * Runs the Flyway schema on H2 in PostgreSQL mode, or on a real PostgreSQL database when
 * COURSE_DELIVERY_TEST_POSTGRES_URL, _USER and _PASSWORD are set.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate",
        "learnup.frontend-base-url=https://learnup.example",
        "learnup.enrollment-events.enabled=false", "learnup.course-events.enabled=false",
        "learnup.submission-finalized.enabled=false"
})
@ActiveProfiles("test")
abstract class CourseDeliveryDatabaseTest {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String postgres = System.getenv("COURSE_DELIVERY_TEST_POSTGRES_URL");
        registry.add("spring.datasource.url", () -> postgres == null
                ? "jdbc:h2:mem:course_delivery_it;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;LOCK_TIMEOUT=10000" : postgres);
        if (postgres != null) {
            registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
            registry.add("spring.datasource.username", () -> System.getenv("COURSE_DELIVERY_TEST_POSTGRES_USER"));
            registry.add("spring.datasource.password", () -> System.getenv("COURSE_DELIVERY_TEST_POSTGRES_PASSWORD"));
            registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        }
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired NotificationRepository notificationRows;
    @SpyBean NotificationService notificationService;

    @BeforeEach
    void resetNotificationSpy() {
        reset(notificationService);
    }

    long notices(UUID recipient) {
        return notificationRows.findByRecipientUserIdOrderByCreatedAtDesc(recipient, Pageable.unpaged()).getTotalElements();
    }

    String status(CourseDeliveryTable table, UUID eventId, UUID recipient, String channel) {
        return jdbc.queryForObject("SELECT status FROM " + table.tableName()
                + " WHERE event_id = ? AND recipient_user_id = ? AND channel = ?", String.class, eventId, recipient, channel);
    }

    int attempts(CourseDeliveryTable table, UUID eventId, UUID recipient, String channel) {
        return jdbc.queryForObject("SELECT attempts FROM " + table.tableName()
                + " WHERE event_id = ? AND recipient_user_id = ? AND channel = ?", Integer.class, eventId, recipient, channel);
    }

    /** How long a test waits for another session to block on a row lock. */
    static final Duration LOCK_WAIT_TIMEOUT = Duration.ofSeconds(10);

    private boolean postgres() {
        return Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection ->
                "PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())));
    }

    /**
     * The database session of the connection this thread uses now. Called inside a transaction, it identifies the
     * session that holds that transaction's locks.
     */
    int currentSession() {
        Integer session = jdbc.queryForObject(postgres() ? "SELECT pg_backend_pid()" : "SELECT SESSION_ID()",
                Integer.class);
        if (session == null) throw new IllegalStateException("TEST_SESSION_UNKNOWN");
        return session;
    }

    /**
     * Returns once a session is blocked by {@code ownerSession} while running a statement on this table, so a test can
     * tell a takeover that waits for the owner's lock from one that has not reached the database yet, or from one
     * blocked by an unrelated session. Fails after {@link #LOCK_WAIT_TIMEOUT}.
     */
    void awaitSessionBlockedBy(CourseDeliveryTable table, int ownerSession) throws InterruptedException {
        String blocked = postgres()
                ? "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database()"
                        + " AND ? = ANY(pg_blocking_pids(pid)) AND lower(query) LIKE ?"
                : "SELECT count(*) FROM INFORMATION_SCHEMA.SESSIONS"
                        + " WHERE BLOCKER_ID = ? AND LOWER(EXECUTING_STATEMENT) LIKE ?";
        String statementOnTable = "%" + table.tableName() + "%";
        long deadline = System.nanoTime() + LOCK_WAIT_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            Long sessions = jdbc.queryForObject(blocked, Long.class, ownerSession, statementOnTable);
            if (sessions != null && sessions > 0) return;
            Thread.sleep(20);
        }
        throw new AssertionError("No session was blocked by session " + ownerSession + " on "
                + table.tableName() + " within " + LOCK_WAIT_TIMEOUT.toSeconds() + " s");
    }

    /** Makes the current claim look abandoned, as if its consumer stopped more than one lease ago. */
    void expireClaim(CourseDeliveryTable table, UUID eventId, UUID recipient, String channel) {
        jdbc.update("UPDATE " + table.tableName() + " SET claimed_at = claimed_at - INTERVAL '10' MINUTE"
                + " WHERE event_id = ? AND recipient_user_id = ? AND channel = ?", eventId, recipient, channel);
    }
}
