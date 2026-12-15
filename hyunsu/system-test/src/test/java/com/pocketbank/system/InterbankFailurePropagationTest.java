package com.pocketbank.system;

import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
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
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

// 세 서비스를 실제 프로세스로 띄워 타행 송금을 끝까지 보내고, 상대 은행 장애가 어디까지 번지는지 본다
// 요청 스레드는 채널계·대외계 4개씩(RunningServices). 대외계에 송금 4건이 상대 은행을 기다리면 대외계 스레드가 모두 잡힌다
class InterbankFailurePropagationTest {

    static final String SLOW_RECEIVER = "200-0000000001";
    static final String REJECTING_RECEIVER = "200-0000000009";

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

    @BeforeEach
    void 상대_은행() {
        services.bank.resetAll();
        services.bank.stubFor(post("/transfers").willReturn(okJson("{\"status\":\"COMPLETED\"}")));
        services.bank.stubFor(post("/transfers")
                .withRequestBody(equalToJson("{\"accountNumber\":\"" + SLOW_RECEIVER + "\"}", true, true))
                .willReturn(okJson("{\"status\":\"COMPLETED\"}").withFixedDelay(5000)));
        services.bank.stubFor(post("/transfers")
                .withRequestBody(equalToJson("{\"accountNumber\":\"" + REJECTING_RECEIVER + "\"}", true, true))
                .willReturn(okJson("{\"status\":\"REJECTED\"}")));
    }

    @Test
    void 타행_송금이_세_서비스를_거쳐_끝나면_돈이_나가고_내역에_남는다() throws Exception {
        String account = openWith(1000);

        HttpResponse<String> response = interbankTransfer(account, "200-0000000002", 700);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<String>read(response.body(), "$.data.status")).isEqualTo("SUCCEEDED");
        // 남은 300 만 나간다(보류가 확정돼 잔액이 줄었다)
        assertThat(withdraw(account, 301).statusCode()).isEqualTo(422);
        assertThat(withdraw(account, 300).statusCode()).isEqualTo(200);
        String history = send(HttpRequest.newBuilder(services.channel("/api/accounts/" + account + "/transactions"))
                        .header("Authorization", services.authorization())
                        .GET()
                        .build())
                .body();
        assertThat(JsonPath.<List<String>>read(history, "$.data.items[*].type"))
                .containsExactly("WITHDRAWAL", "INTERBANK_TRANSFER_OUT", "DEPOSIT");
    }

    @Test
    void 상대_은행이_거절하면_422이고_묶였던_돈을_다시_쓸_수_있다() throws Exception {
        String account = openWith(1000);

        HttpResponse<String> response = interbankTransfer(account, REJECTING_RECEIVER, 700);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(JsonPath.<String>read(response.body(), "$.code")).isEqualTo("INTERBANK_TRANSFER_REJECTED");
        assertThat(withdraw(account, 1000).statusCode()).isEqualTo(200);
    }

    @Test
    void 상대_은행이_느려_송금이_대외계_요청_스레드를_모두_잡아도_계정계_조회는_1초_안에_답한다() throws Exception {
        String sender = openWith(1000);
        String other = openWith(0);
        // 채널계는 대외계 동시 호출을 상한까지만 보낸다. 대외계 스레드를 다 잡으려면 대외계를 직접 부른다
        List<CompletableFuture<HttpResponse<String>>> slowTransfers =
                slowTransfers(i -> services.interbank("/internal/accounts/" + sender + "/interbank-transfers"));

        HttpRequest query = HttpRequest.newBuilder(services.account("/internal/accounts/" + other + "/transactions"))
                .header("X-Customer-Id", services.customerId())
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
        // 송금이 검증에서 거절됐다면 대외계 스레드를 잡지 않았다. 모두 상대 은행까지 갔는지 본다
        assertThat(slowTransfers)
                .allSatisfy(t -> assertThat(t.join().statusCode()).isEqualTo(200));
    }

    // 계정계는 격리됐지만 고객은 채널계를 거친다. 채널계가 대외계 동시 호출을 상한까지만 보내 나머지 스레드로 조회를 받는다
    @Test
    void 상대_은행이_느려도_채널계를_거친_계좌_조회는_1초_안에_답한다() throws Exception {
        String sender = openWith(1000);
        String other = openWith(0);
        List<CompletableFuture<HttpResponse<String>>> slowTransfers =
                slowTransfers(i -> services.channel("/api/accounts/" + sender + "/interbank-transfers"));

        HttpRequest query = HttpRequest.newBuilder(services.channel("/api/accounts/" + other + "/transactions"))
                .header("Authorization", services.authorization())
                .timeout(Duration.ofSeconds(1))
                .GET()
                .build();
        try {
            assertThat(client.send(query, HttpResponse.BodyHandlers.ofString()).statusCode())
                    .isEqualTo(200);
        } catch (HttpTimeoutException blocked) {
            throw new AssertionError("채널계 조회가 1초 안에 답하지 못했다(채널계 요청 스레드 고갈)", blocked);
        } finally {
            CompletableFuture.allOf(slowTransfers.toArray(CompletableFuture[]::new))
                    .join();
        }
        // 상한을 넘은 송금은 대외계로 보내지 않고 바로 거절됐다
        assertThat(slowTransfers.stream().map(t -> t.join().body()).filter(body -> "SERVICE_BUSY"
                        .equals(JsonPath.read(body, "$.code"))))
                .hasSize(slowTransfers.size() - RunningServices.INTERBANK_CONCURRENT_CALLS);
    }

    // 느린 송금을 요청 스레드 수만큼 보내고, 받는 쪽 스레드를 잡을 시간을 준다
    private List<CompletableFuture<HttpResponse<String>>> slowTransfers(IntFunction<URI> uri)
            throws InterruptedException {
        List<CompletableFuture<HttpResponse<String>>> transfers = new ArrayList<>();
        for (int i = 0; i < RunningServices.REQUEST_THREADS; i++) {
            transfers.add(client.sendAsync(
                    postJson(uri.apply(i), transferBody(SLOW_RECEIVER, 100)), HttpResponse.BodyHandlers.ofString()));
        }
        Thread.sleep(1000);
        return transfers;
    }

    private String openWith(int amount) throws Exception {
        String body = send(postJson(services.channel("/api/accounts"), "{\"ownerName\":\"홍길동\"}"))
                .body();
        String account = JsonPath.read(body, "$.data.accountNumber");
        if (amount > 0) {
            HttpResponse<String> deposit = send(postJson(
                    services.channel("/api/accounts/" + account + "/deposits"), "{\"amount\":" + amount + "}"));
            assertThat(deposit.statusCode()).isEqualTo(200);
        }
        return account;
    }

    private HttpResponse<String> withdraw(String account, int amount) throws Exception {
        return send(
                postJson(services.channel("/api/accounts/" + account + "/withdrawals"), "{\"amount\":" + amount + "}"));
    }

    private HttpResponse<String> interbankTransfer(String account, String receiver, int amount) throws Exception {
        return send(interbankTransferRequest(account, receiver, amount));
    }

    private HttpRequest interbankTransferRequest(String account, String receiver, int amount) {
        return postJson(
                services.channel("/api/accounts/" + account + "/interbank-transfers"), transferBody(receiver, amount));
    }

    private static String transferBody(String receiver, int amount) {
        return "{\"toBankCode\":\"088\",\"toAccountNumber\":\"" + receiver + "\",\"amount\":" + amount + "}";
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest postJson(URI uri, String json) {
        return HttpRequest.newBuilder(uri)
                .header("Authorization", services.authorization())
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                // 대외계 내부 API 를 직접 부를 때 쓴다. 채널계는 이 헤더를 무시하고 토큰에서 꺼낸다
                .header("X-Customer-Id", services.customerId())
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
    }
}
