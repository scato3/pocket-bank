package com.pocketbank.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.shared.ErrorReporter;
import io.sentry.SentryLevel;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

// 다른 세션(마이그레이션 등)이 알림 테이블을 잠가 잠금 대기 초과(55P03)가 이어져도 DLT 로 보내지 않고, 오래 걸리면 한 번 알리고, 풀리면 처리한다
// 다른 테스트 컨텍스트가 메시지를 가져가지 않게 전용 토픽을 쓰고, 잠금 대기·재시도 간격을 줄인다
@SpringBootTest(
        properties = {
            "pocketbank.transaction-events.topic=" + TransactionEventRetryTest.TOPIC,
            "spring.datasource.hikari.data-source-properties.options="
                    + "-c lock_timeout=200ms -c statement_timeout=5s -c idle_in_transaction_session_timeout=10s",
            "pocketbank.transaction-events.retry.initial-interval=100ms",
            "pocketbank.transaction-events.retry.max-interval=500ms"
        })
@Import(TestcontainersConfiguration.class)
class TransactionEventRetryTest {

    static final String TOPIC = "pocketbank.test.retry-transaction-posted";

    @TestConfiguration(proxyBeanMethods = false)
    static class Topic {
        @Bean
        NewTopic retryTestTopic() {
            return TopicBuilder.name(TOPIC).partitions(1).build();
        }
    }

    @Autowired
    KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    JdbcClient jdbcClient;

    @MockitoBean
    ErrorReporter errorReporter;

    @Test
    void 테이블이_잠겨_있는_동안_DLT로_보내지_않고_한_번_알리고_풀리면_처리한다() throws Exception {
        UUID id = UUID.randomUUID();
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> lockHolder = CompletableFuture.runAsync(() -> {
            try (Connection owner =
                            TestcontainersConfiguration.ownerDataSource().getConnection();
                    Statement statement = owner.createStatement()) {
                owner.setAutoCommit(false);
                statement.execute("LOCK TABLE received_transactions IN ACCESS EXCLUSIVE MODE");
                locked.countDown();
                release.await(30, TimeUnit.SECONDS);
                owner.rollback();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        try {
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            kafkaTemplate.send(TOPIC, id.toString(), deposit(id)).get();

            // 5번째 전달(간격 0.1+0.2+0.4+0.5초 뒤)에 알린다. 그 뒤로 몇 초 더 잠가 둬도 다시 알리거나 DLT 로 보내지 않는다
            verify(errorReporter, timeout(10_000))
                    .reportAlert("transaction event retrying", SentryLevel.WARNING, "notification-retrying", Map.of());
            verify(errorReporter, after(3_000).times(1))
                    .reportAlert(eq("transaction event retrying"), any(), anyString(), anyMap());
            verify(errorReporter, never())
                    .reportAlert(eq("transaction event dead-lettered"), any(), anyString(), anyMap());
            assertThat(deadLetterCount()).isZero();
        } finally {
            release.countDown();
            lockHolder.get(10, TimeUnit.SECONDS);
        }

        Awaitility.await()
                .atMost(Duration.ofSeconds(10))
                .until(() -> jdbcClient
                                .sql("SELECT count(*) FROM received_transactions WHERE transaction_id = :id")
                                .param("id", id)
                                .query(Integer.class)
                                .single()
                        == 1);
        assertThat(deadLetterCount()).isZero();
    }

    private static long deadLetterCount() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, TestcontainersConfiguration.kafkaBootstrapServers());
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            List<TopicPartition> partitions = consumer.partitionsFor(TOPIC + KafkaErrorHandling.DLT_SUFFIX).stream()
                    .map(p -> new TopicPartition(p.topic(), p.partition()))
                    .toList();
            assertThat(partitions).isNotEmpty();
            return consumer.endOffsets(partitions).values().stream()
                    .mapToLong(Long::longValue)
                    .sum();
        }
    }

    private static String deposit(UUID id) {
        return "{\"transactionId\":\"" + id + "\",\"type\":\"DEPOSIT\",\"postedAt\":\"2026-12-10T01:00:00Z\","
                + "\"accountingDate\":\"2026-12-10\",\"movements\":[{\"accountNumber\":\"100-0000000009\","
                + "\"direction\":\"IN\",\"amount\":1000}]}";
    }
}
