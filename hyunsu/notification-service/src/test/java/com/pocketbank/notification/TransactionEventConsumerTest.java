package com.pocketbank.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import com.jayway.jsonpath.JsonPath;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.shared.ErrorReporter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.client.RestTestClient;

// 실제 Kafka·PostgreSQL 로 거래 이벤트 소비를 본다. Kafka 는 같은 메시지를 다시 줄 수 있다(최소 한 번 전달)
@SpringBootTest(webEnvironment = RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@AutoConfigureRestTestClient
@ExtendWith(OutputCaptureExtension.class)
class TransactionEventConsumerTest {

    static final String TOPIC = "pocketbank.account.transaction-posted";

    @Autowired
    KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    RestTestClient restTestClient;

    @MockitoBean
    ErrorReporter errorReporter;

    @Test
    void 같은_이벤트를_두_번_받아도_알림은_한_번만_남긴다(CapturedOutput output) throws Exception {
        UUID id = UUID.randomUUID();
        String message = transfer(id, "100-0000000001", "100-0000000002");

        kafkaTemplate.send(TOPIC, id.toString(), message).get();
        kafkaTemplate.send(TOPIC, id.toString(), message).get();

        // 두 번째는 실패(재시도·DLT)가 아니라 중복으로 처리돼야 한다
        Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> output.getAll()
                .contains("duplicate transaction event ignored transactionId=" + id));
        assertThat(notificationCount(id)).isEqualTo(2);
        assertThat(jdbcClient
                        .sql("SELECT direction FROM notifications WHERE transaction_id = :id AND account_number = :a")
                        .param("id", id)
                        .param("a", "100-0000000001")
                        .query(String.class)
                        .single())
                .isEqualTo("OUT");
    }

    @Test
    void 보내는_쪽이_필드를_더해도_읽는다() throws Exception {
        UUID id = UUID.randomUUID();
        String message = deposit(id, "100-0000000003").replaceFirst("\\{", "{\"addedLater\":\"x\",");

        kafkaTemplate.send(TOPIC, id.toString(), message).get();

        awaitReceived(id);
        assertThat(notificationCount(id)).isEqualTo(1);
    }

    @Test
    void 읽을_수_없는_메시지는_DLT로_보내고_다음_메시지는_처리한다() throws Exception {
        String poisonKey = UUID.randomUUID().toString();
        UUID next = UUID.randomUUID();
        try (KafkaConsumer<String, String> deadLetters = subscribe(TOPIC + ".dlt")) {
            kafkaTemplate.send(TOPIC, 0, poisonKey, "not json").get();
            kafkaTemplate
                    .send(TOPIC, 0, next.toString(), deposit(next, "100-0000000004"))
                    .get();

            awaitReceived(next);
            List<String> keys = new ArrayList<>();
            Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> {
                deadLetters.poll(Duration.ofMillis(200)).forEach(r -> keys.add(r.key()));
                return keys.contains(poisonKey);
            });
        }
        verify(errorReporter).reportAlert(eq("transaction event dead-lettered"), any(), anyString(), eq(Map.of()));
    }

    @Test
    void 검사에_어긋난_메시지는_DB에_닿기_전에_가려_바로_DLT로_보낸다() throws Exception {
        // DB 에서 나는 오류는 끝없이 다시 시도하므로, 여기서 못 가리면 파티션이 멈춘다
        String ok = deposit(UUID.randomUUID(), "100-0000000006");
        Map<String, String> poisons = new LinkedHashMap<>();
        poisons.put("null body", "null");
        poisons.put("null movement", ok.replaceFirst("\\[\\{.*\\}\\]", "[null]"));
        poisons.put("no transactionId", ok.replaceFirst("\"transactionId\":\"[^\"]+\",", ""));
        poisons.put("no type", ok.replace("\"type\":\"DEPOSIT\",", ""));
        poisons.put("long type", ok.replace("DEPOSIT", "D".repeat(31)));
        poisons.put("no postedAt", ok.replace("\"postedAt\":\"2026-12-09T01:00:00Z\",", ""));
        poisons.put("no movements", ok.replaceFirst(",\"movements\":\\[.*\\]", ""));
        poisons.put("no account", ok.replace("\"accountNumber\":\"100-0000000006\",", ""));
        poisons.put("long account", ok.replace("100-0000000006", "100-00000000000000006"));
        poisons.put("null direction", ok.replace("\"IN\"", "null"));
        poisons.put("bad direction", ok.replace("\"IN\"", "\"SIDEWAYS\""));
        poisons.put("no amount", ok.replace(",\"amount\":1000", ""));
        poisons.put("zero amount", ok.replace(":1000}", ":0}"));
        poisons.put("fraction amount", ok.replace(":1000}", ":1000.5}"));
        poisons.put("20 digit amount", ok.replace(":1000}", ":" + "1" + "0".repeat(19) + "}"));
        poisons.put("huge exponent amount", ok.replace(":1000}", ":1E+2147483647}"));
        Map<String, String> keys = new LinkedHashMap<>();
        poisons.keySet().forEach(name -> keys.put(UUID.randomUUID().toString(), name));
        assertThat(poisons.values()).doesNotHaveDuplicates().doesNotContain(ok);
        try (KafkaConsumer<String, String> deadLetters = subscribe(TOPIC + ".dlt")) {
            for (Map.Entry<String, String> key : keys.entrySet()) {
                kafkaTemplate
                        .send(TOPIC, 0, key.getKey(), poisons.get(key.getValue()))
                        .get();
            }

            List<String> received = new ArrayList<>();
            Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                deadLetters.poll(Duration.ofMillis(200)).forEach(r -> received.add(r.key()));
                assertThat(keys.keySet().stream()
                                .filter(k -> !received.contains(k))
                                .map(keys::get))
                        .isEmpty();
            });
        }
    }

    @Test
    void 받은_거래_번호만_돌려준다() throws Exception {
        UUID received = UUID.randomUUID();
        UUID missing = UUID.randomUUID();
        kafkaTemplate
                .send(TOPIC, received.toString(), deposit(received, "100-0000000005"))
                .get();
        awaitReceived(received);

        String body = restTestClient
                .post()
                .uri("/internal/notifications/received")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("transactionIds", List.of(received, missing)))
                .exchange()
                .expectStatus()
                .isOk()
                .returnResult(String.class)
                .getResponseBody();

        assertThat(JsonPath.<List<String>>read(body, "$.data.transactionIds")).containsExactly(received.toString());
    }

    private void awaitReceived(UUID id) {
        Awaitility.await()
                .atMost(Duration.ofSeconds(15))
                .until(() -> jdbcClient
                                .sql("SELECT count(*) FROM received_transactions WHERE transaction_id = :id")
                                .param("id", id)
                                .query(Integer.class)
                                .single()
                        == 1);
    }

    private int notificationCount(UUID id) {
        return jdbcClient
                .sql("SELECT count(*) FROM notifications WHERE transaction_id = :id")
                .param("id", id)
                .query(Integer.class)
                .single();
    }

    private static KafkaConsumer<String, String> subscribe(String topic) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, TestcontainersConfiguration.kafkaBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props);
        consumer.subscribe(List.of(topic));
        return consumer;
    }

    private static String deposit(UUID id, String account) {
        return "{\"transactionId\":\"" + id + "\",\"type\":\"DEPOSIT\",\"postedAt\":\"2026-12-09T01:00:00Z\","
                + "\"accountingDate\":\"2026-12-09\",\"movements\":[{\"accountNumber\":\"" + account
                + "\",\"direction\":\"IN\",\"amount\":1000}]}";
    }

    private static String transfer(UUID id, String from, String to) {
        return "{\"transactionId\":\"" + id + "\",\"type\":\"TRANSFER\",\"postedAt\":\"2026-12-09T01:00:00Z\","
                + "\"accountingDate\":\"2026-12-09\",\"movements\":[{\"accountNumber\":\"" + from
                + "\",\"direction\":\"OUT\",\"amount\":300},{\"accountNumber\":\"" + to
                + "\",\"direction\":\"IN\",\"amount\":300}]}";
    }
}
