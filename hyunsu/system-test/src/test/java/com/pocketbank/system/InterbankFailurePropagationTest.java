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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

// 세 서비스를 실제 프로세스로 띄워 타행 송금을 끝까지 보내고, 상대 은행 장애가 어디까지 번지는지 본다
// 요청 스레드는 채널계·대외계 4개씩(RunningServices). 송금 4건이 상대 은행을 기다리면 그 서비스의 스레드가 모두 잡힌다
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
    void 상대_은행이_느려_송금이_요청_스레드를_모두_잡아도_계정계_조회는_1초_안에_답한다() throws Exception {
        String sender = openWith(1000);
        String other = openWith(0);
        List<CompletableFuture<HttpResponse<String>>> slowTransfers = slowTransfers(sender);

        HttpRequest query = HttpRequest.newBuilder(services.account("/internal/accounts/" + other + "/transactions"))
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

    // 계정계는 격리됐지만 고객은 채널계를 거친다. 채널계 스레드가 느린 송금을 기다리면 같은 조회가 막힌다
    @Disabled("재현: 채널계가 대외계 응답을 기다리며 스레드를 쥔다. 시간 상한·서킷 브레이커로 고친 뒤 켠다")
    @Test
    void 상대_은행이_느려도_채널계를_거친_계좌_조회는_1초_안에_답한다() throws Exception {
        String sender = openWith(1000);
        String other = openWith(0);
        List<CompletableFuture<HttpResponse<String>>> slowTransfers = slowTransfers(sender);

        HttpRequest query = HttpRequest.newBuilder(services.channel("/api/accounts/" + other + "/transactions"))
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
    }

    // 채널계를 거친 느린 송금 4건. 대외계·채널계 요청 스레드 4개를 모두 잡을 때까지 기다린다
    private List<CompletableFuture<HttpResponse<String>>> slowTransfers(String sender) throws InterruptedException {
        List<CompletableFuture<HttpResponse<String>>> transfers = new ArrayList<>();
        for (int i = 0; i < RunningServices.REQUEST_THREADS; i++) {
            transfers.add(client.sendAsync(
                    interbankTransferRequest(sender, SLOW_RECEIVER, 100), HttpResponse.BodyHandlers.ofString()));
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
                services.channel("/api/accounts/" + account + "/interbank-transfers"),
                "{\"toBankCode\":\"088\",\"toAccountNumber\":\"" + receiver + "\",\"amount\":" + amount + "}");
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static HttpRequest postJson(URI uri, String json) {
        return HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
    }
}
