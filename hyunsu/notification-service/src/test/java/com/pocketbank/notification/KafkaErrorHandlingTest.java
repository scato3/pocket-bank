package com.pocketbank.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.pocketbank.shared.ErrorReporter;
import io.sentry.SentryLevel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.transaction.CannotCreateTransactionException;

// 다시 시도가 길어질 때와 DLT 전송이 실패할 때의 신호(로그·Sentry)
@ExtendWith(OutputCaptureExtension.class)
class KafkaErrorHandlingTest {

    @Test
    void 다시_시도가_오래_걸리면_처음_한_번_알리고_그_뒤로는_로그만_남긴다(CapturedOutput output) {
        ErrorReporter reporter = mock(ErrorReporter.class);
        ConsumerRecord<String, String> record =
                new ConsumerRecord<>("topic", 0, 0, "tx-key", "{\"accountNumber\":\"100-0000000001\"}");
        Exception failing = wrapped(new QueryTimeoutException("slow for 100-0000000001"));

        for (int attempt = 1; attempt <= 7; attempt++) {
            KafkaErrorHandling.signalRetry(record, failing, attempt, 5, reporter);
        }

        verify(reporter, times(1))
                .reportAlert("transaction event retrying", SentryLevel.WARNING, "notification-retrying", Map.of());
        assertThat(output.getAll())
                .doesNotContain("attempt=4")
                .contains("key=tx-key attempt=5 error=QueryTimeoutException", "attempt=7")
                .doesNotContain("100-0000000001");
    }

    @Test
    void DLT로도_못_보내면_시도마다_로그를_남기고_알림은_메시지마다_한_번(CapturedOutput output) {
        ErrorReporter reporter = mock(ErrorReporter.class);
        KafkaErrorHandling.DeadLetterFailures failures = new KafkaErrorHandling.DeadLetterFailures(reporter);
        ConsumerRecord<String, String> first =
                new ConsumerRecord<>("topic", 0, 0, "tx-key", "{\"accountNumber\":\"100-0000000001\"}");
        ConsumerRecord<String, String> second = new ConsumerRecord<>("topic", 0, 1, "tx-next", "{}");

        for (int i = 0; i < 3; i++) {
            failures.signal(first, wrapped(new IllegalStateException("send failed for 100-0000000001")));
        }
        failures.signal(second, new IllegalStateException("send failed"));

        verify(reporter, times(2))
                .reportAlert(
                        "transaction event dead-letter failed",
                        SentryLevel.ERROR,
                        "notification-dead-letter-failed",
                        Map.of());
        assertThat(output.getAll().split("dead-letter failed key=tx-key error=IllegalStateException", -1))
                .hasSize(4);
        assertThat(output.getAll()).doesNotContain("100-0000000001");
    }

    @Test
    void 여러_파티션이_번갈아_DLT_전송에_실패해도_메시지마다_한_번만_알린다() {
        ErrorReporter reporter = mock(ErrorReporter.class);
        KafkaErrorHandling.DeadLetterFailures failures = new KafkaErrorHandling.DeadLetterFailures(reporter);
        ConsumerRecord<String, String> a = new ConsumerRecord<>("topic", 0, 5, "a", "{}");
        ConsumerRecord<String, String> b = new ConsumerRecord<>("topic", 1, 5, "b", "{}");

        for (int i = 0; i < 3; i++) {
            failures.signal(a, new IllegalStateException("send failed"));
            failures.signal(b, new IllegalStateException("send failed"));
        }

        verify(reporter, times(2))
                .reportAlert(
                        "transaction event dead-letter failed",
                        SentryLevel.ERROR,
                        "notification-dead-letter-failed",
                        Map.of());
    }

    @Test
    void 장애_중_예외_종류가_바뀌어도_시도_횟수를_이어_세어_한_번_알린다() {
        ErrorReporter reporter = mock(ErrorReporter.class);
        DefaultErrorHandler handler = new KafkaErrorHandling()
                .kafkaErrorHandler(
                        mock(KafkaOperations.class),
                        reporter,
                        new TransactionEventProperties(
                                "topic",
                                new TransactionEventProperties.Retry(Duration.ofMillis(1), Duration.ofMillis(1), 5)));
        ConsumerRecord<String, String> record = new ConsumerRecord<>("topic", 0, 0, "tx-key", "{}");
        MessageListenerContainer container = mock(MessageListenerContainer.class);
        when(container.isRunning()).thenReturn(true);

        for (int attempt = 1; attempt <= 8; attempt++) {
            Exception error = attempt % 2 == 0
                    ? new QueryTimeoutException("slow")
                    : new CannotCreateTransactionException("no connection");
            assertThatThrownBy(() ->
                            handler.handleRemaining(wrapped(error), List.of(record), mock(Consumer.class), container))
                    // 아직 다시 시도 중(DLT 로 보내지 않음)이라 컨테이너에 다시 받으라고 던진다
                    .hasMessage("Record in retry and not yet recovered");
        }

        verify(reporter, times(1))
                .reportAlert("transaction event retrying", SentryLevel.WARNING, "notification-retrying", Map.of());
    }

    // 리스너 예외는 컨테이너가 감싸서 넘긴다
    private static Exception wrapped(Exception cause) {
        return new ListenerExecutionFailedException("listener failed", cause);
    }
}
