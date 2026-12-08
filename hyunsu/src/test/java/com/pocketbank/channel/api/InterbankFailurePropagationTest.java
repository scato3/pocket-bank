package com.pocketbank.channel.api;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.jayway.jsonpath.JsonPath;
import com.pocketbank.TestAccounts;
import com.pocketbank.TestcontainersConfiguration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

// 장애 전파: 상대 은행이 느리면 타행 송금 요청이 요청 스레드를 붙잡아, 상관없는 계좌 조회까지 멈춘다
// 앱 하나라 계정계 조회와 대외계 호출이 같은 요청 스레드 풀을 쓴다. 스레드를 4개로 줄여 200개일 때의 고갈을 빠르게 보인다
// 서비스 분리(account-service 가 따로 뜸) 뒤에 account-service 의 조회로 옮겨 켠다. 지금 켜면 실패한다(재현)
@Disabled("레슨 16 재현: 모놀리스에서는 실패한다. 서비스 분리 뒤 account-service 조회로 옮겨 켠다")
@SpringBootTest(
        webEnvironment = RANDOM_PORT,
        properties = {"server.tomcat.threads.max=4", "pocketbank.external-bank.read-timeout=10s"})
@Import(TestcontainersConfiguration.class)
class InterbankFailurePropagationTest {

    @RegisterExtension
    static WireMockExtension bank = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void externalBank(DynamicPropertyRegistry registry) {
        registry.add("pocketbank.external-bank.base-url", bank::baseUrl);
    }

    @LocalServerPort
    int port;

    final HttpClient client = HttpClient.newHttpClient();
    final List<String> createdAccountNumbers = new ArrayList<>();

    @AfterEach
    void 커밋된_계좌_지우기() {
        TestAccounts.deleteAll(createdAccountNumbers);
    }

    @Test
    void 상대_은행이_느려도_계좌_조회는_1초_안에_답한다() throws Exception {
        bank.stubFor(post("/transfers")
                .willReturn(okJson("{\"status\":\"COMPLETED\"}").withFixedDelay(5000)));
        String sender = open();
        deposit(sender, 1000);
        String other = open();
        List<CompletableFuture<HttpResponse<String>>> slowTransfers = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            slowTransfers.add(client.sendAsync(
                    postJson(
                            "/api/accounts/" + sender + "/interbank-transfers",
                            "{\"toBankCode\":\"088\",\"toAccountNumber\":\"100-0000000001\",\"amount\":100}"),
                    HttpResponse.BodyHandlers.ofString()));
        }
        Thread.sleep(500); // 송금 4건이 요청 스레드 4개를 모두 잡을 때까지

        HttpRequest query = HttpRequest.newBuilder(uri("/api/accounts/" + other + "/transactions"))
                .timeout(Duration.ofSeconds(1))
                .GET()
                .build();
        try {
            assertThat(client.send(query, HttpResponse.BodyHandlers.ofString()).statusCode())
                    .isEqualTo(200);
        } catch (HttpTimeoutException blocked) {
            throw new AssertionError("계좌 조회가 1초 안에 답하지 못했다(요청 스레드 고갈)", blocked);
        } finally {
            CompletableFuture.allOf(slowTransfers.toArray(CompletableFuture[]::new))
                    .join();
        }
    }

    private String open() throws Exception {
        String body = client.send(
                        postJson("/api/accounts", "{\"ownerName\":\"홍길동\"}"), HttpResponse.BodyHandlers.ofString())
                .body();
        String number = JsonPath.read(body, "$.data.accountNumber");
        createdAccountNumbers.add(number);
        return number;
    }

    private void deposit(String account, int amount) throws Exception {
        client.send(
                postJson("/api/accounts/" + account + "/deposits", "{\"amount\":" + amount + "}"),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest postJson(String path, String json) {
        return HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }
}
