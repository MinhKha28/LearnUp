package com.learnup.notification.config;

import com.learnup.notification.enrollment.InvalidEventException;
import com.learnup.notification.enrollment.DeliveryClaimBusyException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.BackOffHandler;
import org.springframework.kafka.listener.ContainerPausingBackOffHandler;
import org.springframework.kafka.listener.DefaultBackOffHandler;
import org.springframework.kafka.listener.ListenerContainerPauseService;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.util.backoff.FixedBackOff;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * What happens when an event cannot be handled: a service that does not answer is tried again with a growing pause;
 * after the last try, and at once for a message that is not a valid event, the message is published to the
 * dead-letter topic and the offset moves on, so one bad message never holds up the ones behind it.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(prefix = "learnup.enrollment-events", name = "enabled", havingValue = "true")
public class EnrollmentEventsKafkaConfig {

    private static final Logger log = LoggerFactory.getLogger(EnrollmentEventsKafkaConfig.class);

    @Bean
    public ThreadPoolTaskScheduler enrollmentClaimScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("enrollment-claim-resume-");
        return scheduler;
    }

    @Bean
    public BackOffHandler enrollmentClaimBackOffHandler(KafkaListenerEndpointRegistry registry,
            @Qualifier("enrollmentClaimScheduler") ThreadPoolTaskScheduler scheduler) {
        ContainerPausingBackOffHandler pausing = new ContainerPausingBackOffHandler(
                new ListenerContainerPauseService(registry, scheduler));
        DefaultBackOffHandler ordinary = new DefaultBackOffHandler();
        return new BackOffHandler() {
            @Override
            public void onNextBackOff(MessageListenerContainer container, Exception exception, long delay) {
                if (isClaimBusy(exception)) pausing.onNextBackOff(container, exception, delay);
                else ordinary.onNextBackOff(container, exception, delay);
            }
        };
    }

    private static boolean isClaimBusy(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof DeliveryClaimBusyException) return true;
        }
        return false;
    }

    // Deployment provisions DLTs; this configuration only publishes failed records.
    @Bean
    public CommonErrorHandler enrollmentEventsErrorHandler(KafkaTemplate<String, String> template,
                                                           EnrollmentEventsProperties properties,
            @Qualifier("enrollmentClaimBackOffHandler") BackOffHandler claimBackOffHandler) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(template,
                // Partition -1: the broker chooses, so the dead-letter topic need not have as many partitions.
                (record, exception) -> new TopicPartition(properties.deadLetterTopicOf(record.topic()), -1));

        // retryAttempts counts the first try, so the pauses are one fewer.
        ExponentialBackOff backOff = new ExponentialBackOff(properties.getRetryInitialBackoff().toMillis(), 2.0);
        backOff.setMaxInterval(properties.getRetryMaxBackoff().toMillis());
        backOff.setMaxAttempts(Math.max(0, properties.getRetryAttempts() - 1));

        DefaultErrorHandler handler = new DefaultErrorHandler((record, exception) -> {
            // When the publish fails it throws and the container tries the record again: nothing is claimed as dead-lettered.
            recoverer.accept(record, exception);
            // Only the place of the message and the kind of failure: never the payload or the text of the error.
            log.error("event=enrollment_event_dead_lettered topic={} partition={} offset={} failure={}",
                    record.topic(), record.partition(), record.offset(), exception.getClass().getSimpleName());
        }, backOff, claimBackOffHandler);
        // A full lease covers any remaining ownership time. Use the configured initial delay as a margin.
        long claimDelay = Math.addExact(properties.getClaimLease().toMillis(),
                Math.max(1, properties.getRetryInitialBackoff().toMillis()));
        FixedBackOff claimBackOff = new FixedBackOff(claimDelay, Math.max(0, properties.getRetryAttempts() - 1));
        handler.setBackOffFunction((record, exception) -> isClaimBusy(exception) ? claimBackOff : backOff);
        handler.addNotRetryableExceptions(InvalidEventException.class);
        return handler;
    }
}
