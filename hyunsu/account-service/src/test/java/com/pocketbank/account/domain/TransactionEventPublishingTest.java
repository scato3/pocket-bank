package com.pocketbank.account.domain;

import static com.pocketbank.TestCustomers.CUSTOMER;
import static com.pocketbank.TestIdempotencyKeys.newKey;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.pocketbank.TestAccounts;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.AccountApi;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

// 커밋된 거래만 알림 이벤트로 나가는지 실제 Kafka 로 본다. 메시지는 원장에서 다시 읽어 만든다
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class TransactionEventPublishingTest {

    static final String TOPIC = "pocketbank.account.transaction-posted";

    @Autowired
    AccountApi accountApi;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    TransactionMessages messages;

    final List<String> createdAccounts = new ArrayList<>();
    KafkaConsumer<String, String> consumer;

    @BeforeEach
    void 구독() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, TestcontainersConfiguration.kafkaBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        consumer = new KafkaConsumer<>(props);
        consumer.subscribe(List.of(TOPIC));
    }

    @AfterEach
    void 정리() {
        consumer.close();
        TestAccounts.deleteAll(createdAccounts);
    }

    @Test
    void 입금이_커밋되면_그_거래의_이벤트가_나간다() {
        String account = open();

        UUID transactionId = accountApi
                .deposit(CUSTOMER, newKey(), account, new BigDecimal("1000"))
                .transactionId();

        String message = awaitMessage(transactionId.toString());
        assertThat(JsonPath.<String>read(message, "$.transactionId")).isEqualTo(transactionId.toString());
        assertThat(JsonPath.<String>read(message, "$.type")).isEqualTo("DEPOSIT");
        assertThat(JsonPath.<List<Map<String, Object>>>read(message, "$.movements"))
                .singleElement()
                .satisfies(m -> {
                    assertThat(m.get("accountNumber")).isEqualTo(account);
                    assertThat(m.get("direction")).isEqualTo("IN");
                    assertThat(m.get("amount")).isEqualTo(1000);
                });
    }

    @Test
    void 이체는_보낸_계좌와_받은_계좌의_움직임을_함께_싣는다() {
        String from = open();
        String to = open();
        accountApi.deposit(CUSTOMER, newKey(), from, new BigDecimal("1000"));

        UUID transactionId = accountApi
                .transfer(CUSTOMER, newKey(), from, to, new BigDecimal("300"))
                .transactionId();

        String message = awaitMessage(transactionId.toString());
        assertThat(JsonPath.<List<String>>read(message, "$.movements[*].accountNumber"))
                .containsExactlyInAnyOrder(from, to);
        assertThat(JsonPath.<List<String>>read(message, "$.movements[?(@.accountNumber == '" + from + "')].direction"))
                .containsExactly("OUT");
        assertThat(JsonPath.<List<String>>read(message, "$.movements[?(@.accountNumber == '" + to + "')].direction"))
                .containsExactly("IN");
        assertThat(JsonPath.<List<Integer>>read(message, "$.movements[*].amount"))
                .containsExactly(300, 300);
    }

    @Test
    void 메시지는_500개씩_나눠_읽고_501번째도_빠뜨리지_않는다() {
        String account = open();
        UUID real = accountApi
                .deposit(CUSTOMER, newKey(), account, new BigDecimal("1000"))
                .transactionId();
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            ids.add(UUID.randomUUID());
        }
        ids.add(real);

        assertThat(messages.find(ids))
                .extracting(TransactionMessage::transactionId)
                .containsExactly(real);
    }

    @Test
    void 전표를_쓴_뒤_롤백된_거래는_이벤트가_나가지_않는다() {
        String account = open();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        tx.executeWithoutResult(status -> {
            accountApi.deposit(CUSTOMER, newKey(), account, new BigDecimal("1000"));
            status.setRollbackOnly();
        });

        List<String> seen = poll(Duration.ofSeconds(3));
        assertThat(seen).noneMatch(message -> message.contains(account));
    }

    private String open() {
        String account = accountApi.open(newKey(), CUSTOMER, "홍길동").accountNumber();
        createdAccounts.add(account);
        return account;
    }

    private String awaitMessage(String key) {
        List<ConsumerRecord<String, String>> found = new ArrayList<>();
        Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> {
            consumer.poll(Duration.ofMillis(200)).forEach(r -> {
                if (key.equals(r.key())) {
                    found.add(r);
                }
            });
            return !found.isEmpty();
        });
        return found.getFirst().value();
    }

    private List<String> poll(Duration duration) {
        List<String> values = new ArrayList<>();
        long deadline = System.nanoTime() + duration.toNanos();
        while (System.nanoTime() < deadline) {
            consumer.poll(Duration.ofMillis(200)).forEach(r -> values.add(r.value()));
        }
        return values;
    }
}
