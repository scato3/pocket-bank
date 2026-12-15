package com.pocketbank.account.domain;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.pocketbank.TestCustomers.CUSTOMER;
import static com.pocketbank.TestIdempotencyKeys.newKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.pocketbank.TestAccounts;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.AccountApi;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;

// 누락 대사: 원장의 커밋된 거래 가운데 알림 서비스가 받지 못한 것을 다시 보낸다. 알림 서비스는 WireMock, Kafka 는 실제
// 시간을 줄여 둔다: 트랜잭션 상한 1초, 대사는 3초 넘게 지난 전표만 본다
@SpringBootTest(
        properties = {"spring.transaction.default-timeout=1s", "pocketbank.transaction-events.reconciliation.lag=3s"})
@Import(TestcontainersConfiguration.class)
class TransactionEventReconciliationJobTest {

    static final String RECEIVED = "/internal/notifications/received";

    @RegisterExtension
    static WireMockExtension notificationService = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void notificationService(DynamicPropertyRegistry registry) {
        registry.add("pocketbank.transaction-events.notification-service.base-url", notificationService::baseUrl);
    }

    @Autowired
    TransactionEventReconciliationJob job;

    @Autowired
    AccountApi accountApi;

    @Autowired
    PlatformTransactionManager transactionManager;

    @MockitoSpyBean
    TransactionEventSender sender;

    @Autowired
    TransactionEventCursor cursor;

    @Autowired
    NotificationReceipts notificationReceipts;

    JdbcClient owner;
    KafkaConsumer<String, String> consumer;
    final List<String> createdAccounts = new ArrayList<>();

    @BeforeEach
    void 준비() {
        owner = JdbcClient.create(TestcontainersConfiguration.ownerDataSource());
        // 앞 테스트가 잡은 대사 잠금(lockAtLeastFor)을 푼다. 행을 지우면 ShedLock 이 다시 만들지 않는다
        owner.sql("UPDATE shedlock SET lock_until = timezone('utc', CURRENT_TIMESTAMP)")
                .update();
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, TestcontainersConfiguration.kafkaBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        consumer = new KafkaConsumer<>(props);
        consumer.subscribe(List.of(TransactionEventPublishingTest.TOPIC));
    }

    @AfterEach
    void 정리() {
        consumer.close();
        TestAccounts.deleteAll(createdAccounts);
    }

    @Test
    void 알림_서비스가_받지_못한_거래를_다시_보내고_구간을_넘긴다() throws Exception {
        startCursorAt(Instant.now().minusMillis(500));
        UUID transactionId = deposit();
        notificationService.stubFor(post(urlEqualTo(RECEIVED)).willReturn(received()));
        waitPastLag();

        Instant runAt = Instant.now();
        job.run();

        assertThat(messagesWithKey(transactionId)).isEqualTo(2);
        // 지금까지가 아니라 lag(3초) 만큼 앞까지만 넘긴다. 그 뒤 구간은 아직 커밋 중일 수 있다
        assertThat(cursor()).isAfter(postedAt(transactionId)).isBefore(runAt.minusSeconds(2));
    }

    @Test
    void 다시_보내기가_실패하면_구간을_넘기지_않는다() {
        Instant start = Instant.now().minusMillis(500);
        startCursorAt(start);
        deposit();
        notificationService.stubFor(post(urlEqualTo(RECEIVED)).willReturn(received()));
        waitPastLag();
        doReturn(CompletableFuture.failedFuture(new IllegalStateException("broker unavailable")))
                .when(sender)
                .send(any());

        assertThatThrownBy(job::run).isInstanceOf(ExecutionException.class);

        assertThat(cursor()).isEqualTo(start.truncatedTo(ChronoUnit.MICROS));
    }

    @Test
    void lag는_트랜잭션_상한의_두_배보다_길어야_한다() {
        // 마지막 문장이 상한 직전이어도 그 뒤 유휴 상한(같은 값)까지 커밋이 늦을 수 있다
        assertThatThrownBy(() -> TransactionEventReconciliationJob.requireLagCoversCommit(
                        Duration.ofSeconds(20), Duration.ofSeconds(10)))
                .isInstanceOf(IllegalStateException.class);
        TransactionEventReconciliationJob.requireLagCoversCommit(Duration.ofSeconds(21), Duration.ofSeconds(10));
    }

    @Test
    void 이미_받은_거래는_다시_보내지_않는다() throws Exception {
        startCursorAt(Instant.now().minusMillis(500));
        UUID transactionId = deposit();
        notificationService.stubFor(post(urlEqualTo(RECEIVED)).willReturn(received(transactionId)));
        waitPastLag();

        job.run();

        // 대사가 실제로 돌아 물어봤고(잠금에 걸려 건너뛴 게 아니다) 구간을 넘겼다
        notificationService.verify(
                postRequestedFor(urlEqualTo(RECEIVED)).withRequestBody(containing(transactionId.toString())));
        assertThat(cursor()).isAfter(postedAt(transactionId));
        assertThat(messagesWithKey(transactionId)).isEqualTo(1);
    }

    @Test
    void 밀린_구간은_한_번에_최대_구간만큼만_본다() throws Exception {
        Instant start = Instant.now().minus(Duration.ofMinutes(10));
        startCursorAt(start);
        notificationService.stubFor(post(urlEqualTo(RECEIVED)).willReturn(received()));

        job.run();

        assertThat(cursor()).isEqualTo(start.plus(Duration.ofMinutes(2)).truncatedTo(ChronoUnit.MICROS));
    }

    @Test
    void 커서는_뒤로_가지_않는다() {
        Instant start = Instant.now();
        startCursorAt(start);

        cursor.advanceTo(start.minusSeconds(60));

        assertThat(cursor()).isEqualTo(start.truncatedTo(ChronoUnit.MICROS));
    }

    @Test
    void 받은_기록은_500개씩_나눠_묻고_501번째도_빠뜨리지_않는다() {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 501; i++) {
            ids.add(UUID.randomUUID());
        }
        notificationService.stubFor(post(urlEqualTo(RECEIVED)).willReturn(received(ids.getLast())));

        assertThat(notificationReceipts.received(ids)).containsExactly(ids.getLast());
        notificationService.verify(2, postRequestedFor(urlEqualTo(RECEIVED)));
        notificationService.verify(postRequestedFor(urlEqualTo(RECEIVED))
                .withRequestBody(containing(ids.getLast().toString())));
    }

    @Test
    void 알림_서비스가_답하지_않으면_구간을_넘기지_않는다() {
        Instant start = Instant.now().minusMillis(500);
        startCursorAt(start);
        deposit();
        notificationService.stubFor(
                post(urlEqualTo(RECEIVED)).willReturn(aResponse().withStatus(500)));
        waitPastLag();

        assertThatThrownBy(job::run).isInstanceOf(RestClientException.class);

        assertThat(cursor()).isEqualTo(start.truncatedTo(ChronoUnit.MICROS));
    }

    @Test
    void 늦게_커밋된_전표도_건너뛰지_않는다() throws Exception {
        // 전표를 쓴(posted_at) 뒤 커밋 전에 대사가 돈다. 그 구간을 지금까지로 닫으면 커밋된 전표를 다시 보지 않는다
        startCursorAt(Instant.now().minusMillis(500));
        notificationService.stubFor(post(urlEqualTo(RECEIVED)).willReturn(received()));
        String account = open();
        CountDownLatch posted = new CountDownLatch(1);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        CompletableFuture<UUID> late = CompletableFuture.supplyAsync(() -> tx.execute(status -> {
            UUID id = accountApi
                    .deposit(CUSTOMER, newKey(), account, new BigDecimal("1000"))
                    .transactionId();
            posted.countDown();
            sleep(500);
            return id;
        }));
        assertThat(posted.await(5, TimeUnit.SECONDS)).isTrue();
        sleep(200);
        job.run(); // 아직 커밋 전

        UUID transactionId = late.get(5, TimeUnit.SECONDS);
        waitPastLag();
        releaseLocks();
        job.run();

        notificationService.verify(
                postRequestedFor(urlEqualTo(RECEIVED)).withRequestBody(containing(transactionId.toString())));
    }

    private String open() {
        String account = accountApi.open(newKey(), CUSTOMER, "홍길동").accountNumber();
        createdAccounts.add(account);
        return account;
    }

    private UUID deposit() {
        return accountApi
                .deposit(CUSTOMER, newKey(), open(), new BigDecimal("1000"))
                .transactionId();
    }

    private void startCursorAt(Instant at) {
        owner.sql("UPDATE transaction_event_reconciliation SET checked_until = :at")
                .param("at", OffsetDateTime.ofInstant(at, ZoneOffset.UTC))
                .update();
    }

    private Instant cursor() {
        return owner.sql("SELECT checked_until FROM transaction_event_reconciliation")
                .query(OffsetDateTime.class)
                .single()
                .toInstant();
    }

    private Instant postedAt(UUID transactionId) {
        return owner.sql("SELECT posted_at FROM journal_entries WHERE public_id = :id")
                .param("id", transactionId)
                .query(OffsetDateTime.class)
                .single()
                .toInstant();
    }

    private void releaseLocks() {
        owner.sql("UPDATE shedlock SET lock_until = timezone('utc', CURRENT_TIMESTAMP)")
                .update();
    }

    private static void waitPastLag() {
        sleep(3500);
    }

    // 커밋 뒤 발행(1번)이 먼저 도착할 시간을 두고 센다
    private int messagesWithKey(UUID transactionId) {
        int count = 0;
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (System.nanoTime() < deadline) {
            for (var record : consumer.poll(Duration.ofMillis(200))) {
                if (transactionId.toString().equals(record.key())) {
                    count++;
                }
            }
        }
        return count;
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder received(UUID... ids) {
        String list = String.join(
                ",", java.util.Arrays.stream(ids).map(id -> "\"" + id + "\"").toList());
        return okJson("{\"code\":\"SUCCESS\",\"message\":\"성공\",\"data\":{\"transactionIds\":[" + list + "]}}");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
