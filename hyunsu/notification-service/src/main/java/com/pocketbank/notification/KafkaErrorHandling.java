package com.pocketbank.notification;

import com.pocketbank.shared.ErrorReporter;
import io.sentry.SentryLevel;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer.HeaderNames.HeadersToAdd;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.RetryListener;
import org.springframework.util.backoff.ExponentialBackOff;
import tools.jackson.core.JacksonException;

// 처리하지 못한 메시지: 독 메시지(읽을 수 없음·리스너 검사 실패)만 DLT 로 보내고, DB 오류를 포함한 나머지는 끝없이 다시 시도한다
// 함정: 일시 장애를 예외 종류로 골라내면 목록에서 빠진 장애가 DLT 로 가고, 누락 대사도 다시 보지 않아 알림이 영구히 빠진다.
//       대신 코드 버그에도 그 소비 스레드의 파티션이 모두 멈추므로 오래 걸리면 알린다
// 함정: 예외 메시지(읽기 실패한 입력 값 = 계좌번호일 수 있음)를 로그·DLT 헤더에 싣지 않는다
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(TransactionEventProperties.class)
class KafkaErrorHandling {

    private static final Logger log = LoggerFactory.getLogger(KafkaErrorHandling.class);

    static final String DLT_SUFFIX = ".dlt";

    @Bean
    NewTopic transactionPostedDeadLetterTopic(TransactionEventProperties properties) {
        return TopicBuilder.name(properties.topic() + DLT_SUFFIX).partitions(1).build();
    }

    @Bean
    DefaultErrorHandler kafkaErrorHandler(
            KafkaOperations<Object, Object> kafkaTemplate,
            ErrorReporter errorReporter,
            TransactionEventProperties properties) {
        TransactionEventProperties.Retry retry = properties.retry();
        // 파티션을 정하지 않는다(-1). 원래 파티션 번호로 보내면 원래 토픽의 파티션만 늘렸을 때 DLT 전송이 실패해 그 파티션이 막힌다
        DeadLetterPublishingRecoverer deadLetter = new DeadLetterPublishingRecoverer(
                kafkaTemplate, (record, error) -> new TopicPartition(record.topic() + DLT_SUFFIX, -1));
        deadLetter.excludeHeader(HeadersToAdd.EX_MSG, HeadersToAdd.EX_STACKTRACE);
        ExponentialBackOff untilProcessed =
                new ExponentialBackOff(retry.initialInterval().toMillis(), 2);
        untilProcessed.setMaxInterval(retry.maxInterval().toMillis());
        DefaultErrorHandler handler = new DefaultErrorHandler(
                (record, error) -> {
                    deadLetter.accept(record, error);
                    log.error(
                            "transaction event dead-lettered key={} error={}",
                            record.key(),
                            rootCause(error).getClass().getSimpleName());
                    errorReporter.reportAlert(
                            "transaction event dead-lettered", SentryLevel.ERROR, "notification-dead-letter", Map.of());
                },
                untilProcessed);
        handler.addNotRetryableExceptions(JacksonException.class, InvalidTransactionEventException.class);
        // 장애 중 예외 종류가 바뀌어도(시간 초과 ↔ 접속 실패) 시도 횟수를 이어 센다. 처음부터 세면 알림이 안 가거나 여러 번 간다
        handler.setResetStateOnExceptionChange(false);
        DeadLetterFailures deadLetterFailures = new DeadLetterFailures(errorReporter);
        handler.setRetryListeners(new RetryListener() {
            @Override
            public void failedDelivery(ConsumerRecord<?, ?> record, Exception error, int attempt) {
                signalRetry(record, error, attempt, retry.alertFromAttempt(), errorReporter);
            }

            @Override
            public void recoveryFailed(ConsumerRecord<?, ?> record, Exception original, Exception failure) {
                deadLetterFailures.signal(record, failure);
            }
        });
        handler.setLogLevel(KafkaException.Level.DEBUG);
        return handler;
    }

    // 다시 시도가 오래 걸리면 파티션이 멈춘 걸 알 수 있게 한다. 처음 넘어설 때 한 번 알리고, 그 뒤로는 시도마다 로그만
    static void signalRetry(
            ConsumerRecord<?, ?> record,
            Exception error,
            int attempt,
            int alertFromAttempt,
            ErrorReporter errorReporter) {
        if (attempt < alertFromAttempt) {
            return;
        }
        log.warn(
                "transaction event still retrying key={} attempt={} error={}",
                record.key(),
                attempt,
                rootCause(error).getClass().getSimpleName());
        if (attempt == alertFromAttempt) {
            errorReporter.reportAlert(
                    "transaction event retrying", SentryLevel.WARNING, "notification-retrying", Map.of());
        }
    }

    // DLT 로도 못 보냈다. 컨테이너가 그 메시지를 다시 받아 또 보내므로 시도마다 로그, 알림은 메시지마다 한 번
    // 함정: 다시 시도하지 않는 메시지는 처리기가 시도 횟수를 남기지 않는다(실패마다 처음). 파티션별로 마지막에 알린 오프셋을 기억한다
    //       (여러 파티션이 번갈아 실패해도 다시 알리지 않게)
    static final class DeadLetterFailures {

        private final ErrorReporter errorReporter;
        private final Map<TopicPartition, Long> lastAlerted = new ConcurrentHashMap<>();

        DeadLetterFailures(ErrorReporter errorReporter) {
            this.errorReporter = errorReporter;
        }

        void signal(ConsumerRecord<?, ?> record, Exception failure) {
            log.error(
                    "transaction event dead-letter failed key={} error={}",
                    record.key(),
                    rootCause(failure).getClass().getSimpleName());
            Long previous = lastAlerted.put(new TopicPartition(record.topic(), record.partition()), record.offset());
            if (previous == null || previous != record.offset()) {
                errorReporter.reportAlert(
                        "transaction event dead-letter failed",
                        SentryLevel.ERROR,
                        "notification-dead-letter-failed",
                        Map.of());
            }
        }
    }

    private static Throwable rootCause(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }
}
