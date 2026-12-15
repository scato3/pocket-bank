package com.pocketbank.system;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

// 채널계로 한 거래가 계정계 → Kafka → 알림 서비스까지 가는지 실제 프로세스로 본다(두 서비스의 메시지 형식이 맞는지)
class TransactionNotificationTest {

    static RunningServices services;

    final HttpClient client = HttpClient.newHttpClient();

    @BeforeAll
    static void 서비스_띄우기() throws Exception {
        services = new RunningServices().start();
    }

    @AfterAll
    static void 서비스_내리기() {
        services.close();
    }

    @Test
    void 이체가_끝나면_알림_서비스가_그_거래를_받는다() throws Exception {
        String from = open();
        String to = open();
        post(services.channel("/api/accounts/" + from + "/deposits"), "{\"amount\":1000}");

        String body = post(
                services.channel("/api/accounts/" + from + "/transfers"),
                "{\"toAccountNumber\":\"" + to + "\",\"amount\":300}");
        String transactionId = JsonPath.read(body, "$.data.transactionId");

        Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(received(transactionId))
                .containsExactly(transactionId));
    }

    // 채널계 토큰 → 고객 id 헤더 → 계정계 주인 확인이 실제 프로세스 사이에서 이어지는지 본다
    @Test
    void 다른_사용자는_내_계좌에서_출금할_수_없고_없는_계좌와_같은_404를_받는다() throws Exception {
        String mine = open();
        post(services.channel("/api/accounts/" + mine + "/deposits"), "{\"amount\":1000}");
        String stranger = "Bearer " + services.signUp("strangertest");

        HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(services.channel("/api/accounts/" + mine + "/withdrawals"))
                        .header("Authorization", stranger)
                        .header("Content-Type", "application/json")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .POST(HttpRequest.BodyPublishers.ofString("{\"amount\":1000}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(JsonPath.<String>read(response.body(), "$.code")).isEqualTo("ACCOUNT_NOT_FOUND");
    }

    private List<String> received(String transactionId) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(services.notification("/internal/notifications/received"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"transactionIds\":[\"" + transactionId + "\"]}"))
                .build();
        return JsonPath.read(
                client.send(request, HttpResponse.BodyHandlers.ofString()).body(), "$.data.transactionIds");
    }

    private String open() throws Exception {
        return JsonPath.read(
                post(services.channel("/api/accounts"), "{\"ownerName\":\"홍길동\"}"), "$.data.accountNumber");
    }

    private String post(URI uri, String json) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .header("Authorization", services.authorization())
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isBetween(200, 201);
        return response.body();
    }
}
