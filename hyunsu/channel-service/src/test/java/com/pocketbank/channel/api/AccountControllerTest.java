package com.pocketbank.channel.api;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.jayway.jsonpath.JsonPath;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.channel.auth.AccessTokens;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;

// 채널계 공개 API → 계정계·대외계 내부 API(WireMock). 요청을 그대로 넘기고, 업무 오류는 같은 코드로, 응답이 없으면 503 으로 답하는지 본다
// 돈의 규칙(잔액·한도·멱등)은 각 서비스 테스트가 본다
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = RANDOM_PORT)
@AutoConfigureRestTestClient
class AccountControllerTest {

    static final String ACCOUNT = "100-0000000001";

    @RegisterExtension
    static WireMockExtension accountService = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @RegisterExtension
    static WireMockExtension interbankService = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void downstream(DynamicPropertyRegistry registry) {
        registry.add("pocketbank.account-service.base-url", accountService::baseUrl);
        registry.add("pocketbank.account-service.read-timeout", () -> "500ms");
        registry.add("pocketbank.interbank-service.base-url", interbankService::baseUrl);
        registry.add("pocketbank.interbank-service.read-timeout", () -> "500ms");
    }

    @Autowired
    RestTestClient restTestClient;

    @Autowired
    AccessTokens accessTokens;

    static final UUID USER = UUID.randomUUID();

    @BeforeEach
    void logIn() {
        restTestClient = restTestClient
                .mutate()
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + accessTokens.issue(USER, Instant.now()))
                .build();
    }

    @Test
    void 입금은_멱등키와_본문을_계정계에_넘기고_응답을_그대로_돌려준다() {
        accountService.stubFor(post("/internal/accounts/" + ACCOUNT + "/deposits")
                .willReturn(okJson(success("{\"transactionId\":\"3f1c2f4e-0000-4000-8000-000000000001\","
                        + "\"originalTransactionId\":null,\"postedAt\":\"2026-12-08T01:00:00Z\","
                        + "\"account\":" + ACCOUNT_JSON + "}"))));

        String body = deposit("key-1", 200);

        assertThat(JsonPath.<Integer>read(body, "$.data.account.balance")).isEqualTo(1000);
        assertThat(JsonPath.<String>read(body, "$.data.account.status")).isEqualTo("ACTIVE");
        accountService.verify(postRequestedFor(urlEqualTo("/internal/accounts/" + ACCOUNT + "/deposits"))
                .withHeader("Idempotency-Key", equalTo("key-1"))
                .withRequestBody(equalToJson("{\"amount\":1000}")));
    }

    @Test
    void 내부_API에는_고객이_보낸_값이_아니라_토큰의_사용자_id를_고객_id로_싣는다() {
        accountService.stubFor(post("/internal/accounts/" + ACCOUNT + "/deposits")
                .willReturn(okJson(success("{\"transactionId\":\"3f1c2f4e-0000-4000-8000-000000000001\","
                        + "\"originalTransactionId\":null,\"postedAt\":\"2026-12-08T01:00:00Z\","
                        + "\"account\":" + ACCOUNT_JSON + "}"))));

        restTestClient
                .post()
                .uri("/api/accounts/" + ACCOUNT + "/deposits")
                .header("Idempotency-Key", "key-1")
                .header("X-Customer-Id", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("amount", 1000))
                .exchange()
                .expectStatus()
                .isOk();

        accountService.verify(postRequestedFor(urlEqualTo("/internal/accounts/" + ACCOUNT + "/deposits"))
                .withHeader("X-Customer-Id", equalTo(USER.toString())));
    }

    @Test
    void 타행_송금_상태_조회에도_고객_id를_싣는다() {
        UUID id = UUID.randomUUID();
        interbankService.stubFor(get("/internal/accounts/" + ACCOUNT + "/interbank-transfers/" + id)
                .willReturn(okJson(success("{\"transactionId\":\"" + id + "\",\"status\":\"PENDING\","
                        + "\"amount\":700,\"requestedAt\":\"2026-12-08T01:00:00Z\"}"))));

        restTestClient
                .get()
                .uri("/api/accounts/" + ACCOUNT + "/interbank-transfers/" + id)
                .exchange()
                .expectStatus()
                .isOk();

        interbankService.verify(
                getRequestedFor(urlEqualTo("/internal/accounts/" + ACCOUNT + "/interbank-transfers/" + id))
                        .withHeader("X-Customer-Id", equalTo(USER.toString())));
    }

    @Test
    void 내_계좌_목록은_고객_id로_계정계에_묻는다() {
        accountService.stubFor(
                get("/internal/accounts").willReturn(okJson(success("{\"accounts\":[" + ACCOUNT_JSON + "]}"))));

        String body = restTestClient
                .get()
                .uri("/api/accounts")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        assertThat(JsonPath.<List<String>>read(body, "$.data.accounts[*].accountNumber"))
                .containsExactly(ACCOUNT);
        accountService.verify(getRequestedFor(urlEqualTo("/internal/accounts"))
                .withHeader("X-Customer-Id", equalTo(USER.toString())));
    }

    @Test
    void 개설은_멱등키를_계정계에_넘긴다() {
        accountService.stubFor(post("/internal/accounts").willReturn(okJson(success(ACCOUNT_JSON))));

        restTestClient
                .post()
                .uri("/api/accounts")
                .header("Idempotency-Key", "open-1")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("ownerName", "홍길동"))
                .exchange()
                .expectStatus()
                .isCreated();

        accountService.verify(
                postRequestedFor(urlEqualTo("/internal/accounts")).withHeader("Idempotency-Key", equalTo("open-1")));
    }

    @Test
    void 개설에_멱등키가_없으면_400이고_계정계를_부르지_않는다() {
        restTestClient
                .post()
                .uri("/api/accounts")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("ownerName", "홍길동"))
                .exchange()
                .expectStatus()
                .isBadRequest();

        accountService.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void 계정계의_업무_오류는_같은_상태와_코드로_돌려준다() {
        accountService.stubFor(
                post("/internal/accounts/" + ACCOUNT + "/deposits").willReturn(failure(404, "ACCOUNT_NOT_FOUND")));

        String body = deposit("key-1", 404);

        assertThat(JsonPath.<String>read(body, "$.code")).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(JsonPath.<String>read(body, "$.message")).isEqualTo("계좌를 찾을 수 없습니다");
    }

    @Test
    void 계정계가_늦거나_5xx면_503이고_같은_멱등키로_다시_보내라고_안내한다() {
        accountService.stubFor(post("/internal/accounts/" + ACCOUNT + "/deposits")
                .willReturn(okJson(success("{}")).withFixedDelay(1500)));
        assertThat(JsonPath.<String>read(deposit("key-1", 503), "$.code")).isEqualTo("OUTCOME_UNKNOWN");

        accountService.stubFor(post("/internal/accounts/" + ACCOUNT + "/deposits")
                .willReturn(aResponse().withStatus(500)));
        assertThat(JsonPath.<String>read(deposit("key-1", 503), "$.code")).isEqualTo("OUTCOME_UNKNOWN");
    }

    @Test
    void 계정계가_모르는_상태값을_주면_고객에게_흘리지_않고_503이다() {
        accountService.stubFor(post("/internal/accounts/" + ACCOUNT + "/suspend")
                .willReturn(okJson(success(ACCOUNT_JSON.replace("ACTIVE", "FROZEN")))));

        String body = restTestClient
                .post()
                .uri("/api/accounts/{no}/suspend", ACCOUNT)
                .exchange()
                .expectStatus()
                .isEqualTo(503)
                .returnResult(String.class)
                .getResponseBody();

        assertThat(body).doesNotContain("FROZEN");
    }

    @Test
    void 요청의_추적_ID를_내부_서비스에_넘긴다() {
        accountService.stubFor(
                post("/internal/accounts/" + ACCOUNT + "/deposits").willReturn(failure(404, "ACCOUNT_NOT_FOUND")));

        String traceId = restTestClient
                .post()
                .uri("/api/accounts/{no}/deposits", ACCOUNT)
                .header("Idempotency-Key", "key-1")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("amount", 1000))
                .exchange()
                .returnResult(String.class)
                .getResponseHeaders()
                .getFirst("X-Trace-Id");

        accountService.verify(postRequestedFor(urlEqualTo("/internal/accounts/" + ACCOUNT + "/deposits"))
                .withHeader("X-Trace-Id", equalTo(traceId)));
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "GET  | /api/accounts/{no}/transactions",
                "POST | /api/accounts/{no}/deposits",
                "POST | /api/accounts/{no}/withdrawals",
                "POST | /api/accounts/{no}/transfers",
                "POST | /api/accounts/{no}/suspend",
                "POST | /api/accounts/{no}/interbank-transfers",
                "POST | /api/accounts/{no}/transactions/3f1c2f4e-0000-4000-8000-000000000000/cancel"
            })
    void 경로의_계좌번호가_틀리면_400_INVALID_ACCOUNT_NUMBER이고_내부_서비스를_부르지_않는다(String method, String uri) {
        String body = restTestClient
                .method(HttpMethod.valueOf(method))
                .uri(uri, "100--0000000001")
                .header("Idempotency-Key", "key-1")
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"amount\": 1000, \"toAccountNumber\": \"100-0000000002\", \"toBankCode\": \"088\"}")
                .exchange()
                .expectStatus()
                .isBadRequest()
                .returnResult(String.class)
                .getResponseBody();

        assertThat(JsonPath.<String>read(body, "$.code")).isEqualTo("INVALID_ACCOUNT_NUMBER");
        accountService.verify(0, anyRequestedFor(anyUrl()));
        interbankService.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void 멱등키가_없으면_400이고_내부_서비스를_부르지_않는다() {
        restTestClient
                .post()
                .uri("/api/accounts/{no}/deposits", ACCOUNT)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("amount", 1000))
                .exchange()
                .expectStatus()
                .isBadRequest();

        accountService.verify(0, anyRequestedFor(anyUrl()));
    }

    // 채널계가 먼저 거른다. 내부 서비스도 다시 검사하지만, 채널계 검증이 빠지면 내부 서비스의 오류 형식·부하에 기대게 된다
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            quoteCharacter = '`',
            value = {
                "/api/accounts                     | key-1    | {}                                                                   | INVALID_REQUEST",
                "/api/accounts/{no}/deposits       | key-1    | {}                                                                   | INVALID_REQUEST",
                "/api/accounts/{no}/deposits       | key\"1   | {\"amount\":1000}                                                    | INVALID_REQUEST",
                "/api/accounts/{no}/transfers      | key-1    | {\"amount\":1000}                                                    | INVALID_REQUEST",
                "/api/accounts/{no}/transfers      | key-1    | {\"amount\":1000,\"toAccountNumber\":\"100--1\"}                     | INVALID_ACCOUNT_NUMBER",
                "/api/accounts/{no}/interbank-transfers | key-1 | {\"amount\":1000,\"toAccountNumber\":\"200-0000000002\",\"toBankCode\":\"88\"} | INVALID_REQUEST",
                "/api/accounts/{no}/interbank-transfers | key-1 | {\"amount\":1000,\"toBankCode\":\"088\"}                       | INVALID_REQUEST"
            })
    void 본문이나_멱등키가_틀리면_400이고_내부_서비스를_부르지_않는다(String uri, String key, String json, String code) {
        String body = restTestClient
                .post()
                .uri(uri, ACCOUNT)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .body(json)
                .exchange()
                .expectStatus()
                .isBadRequest()
                .returnResult(String.class)
                .getResponseBody();

        assertThat(JsonPath.<String>read(body, "$.code")).isEqualTo(code);
        accountService.verify(0, anyRequestedFor(anyUrl()));
        interbankService.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void 페이지_크기가_100을_넘으면_400이고_계정계를_부르지_않는다() {
        restTestClient
                .get()
                .uri("/api/accounts/{no}/transactions?size=101", ACCOUNT)
                .exchange()
                .expectStatus()
                .isBadRequest();

        accountService.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void 계정계의_커서는_암호화해_내보내고_돌려받으면_풀어서_넘긴다() {
        accountService.stubFor(get(urlPathEqualTo("/internal/accounts/" + ACCOUNT + "/transactions"))
                .willReturn(okJson(success("{\"items\":[{\"transactionId\":\"3f1c2f4e-0000-4000-8000-000000000001\","
                        + "\"type\":\"DEPOSIT\",\"amount\":1000,\"postedAt\":\"2026-12-08T01:00:00Z\"}],"
                        + "\"nextCursor\":4242}"))));

        String first = transactions(ACCOUNT, "?size=1", 200);
        String cursor = JsonPath.read(first, "$.data.nextCursor");

        assertThat(cursor).matches("[A-Za-z0-9_-]{50}").doesNotContain("4242");
        assertThat(JsonPath.<String>read(first, "$.data.items[0].type")).isEqualTo("DEPOSIT");
        transactions(ACCOUNT, "?size=1&cursor=" + cursor, 200);
        accountService.verify(
                getRequestedFor(urlEqualTo("/internal/accounts/" + ACCOUNT + "/transactions?cursor=4242&size=1")));
    }

    @Test
    void 다른_계좌에서_받은_커서는_400_INVALID_CURSOR이고_계정계를_부르지_않는다() {
        accountService.stubFor(get(urlPathEqualTo("/internal/accounts/" + ACCOUNT + "/transactions"))
                .willReturn(okJson(success("{\"items\":[],\"nextCursor\":4242}"))));
        String cursor = JsonPath.read(transactions(ACCOUNT, "?size=1", 200), "$.data.nextCursor");
        accountService.resetRequests();

        String body = transactions("100-0000000002", "?size=1&cursor=" + cursor, 400);

        assertThat(JsonPath.<String>read(body, "$.code")).isEqualTo("INVALID_CURSOR");
        assertThat(body).doesNotContain(cursor);
        accountService.verify(0, anyRequestedFor(anyUrl()));
    }

    @ParameterizedTest
    // 빈 값, 원장 줄 id 를 그대로 넣은 값, Base64 가 아닌 값, 길이가 맞지 않는 값
    @ValueSource(strings = {"", "1", "123456789", "!!!", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"})
    void 위조하거나_잘못된_커서는_400_INVALID_CURSOR(String cursor) {
        transactions(ACCOUNT, "?cursor=" + cursor, 400);

        accountService.verify(0, anyRequestedFor(anyUrl()));
    }

    @ParameterizedTest
    @CsvSource({"SUCCEEDED, 200", "UNKNOWN, 202", "REQUESTED, 202", "PENDING, 202"})
    void 타행_송금은_끝났으면_200_결과를_모르면_202(String status, int httpStatus) {
        interbankService.stubFor(post("/internal/accounts/" + ACCOUNT + "/interbank-transfers")
                .willReturn(okJson(success(interbankTransfer(status)))));

        String body = interbankTransfer(httpStatus);

        assertThat(JsonPath.<String>read(body, "$.data.status")).isEqualTo(status);
        interbankService.verify(postRequestedFor(urlEqualTo("/internal/accounts/" + ACCOUNT + "/interbank-transfers"))
                .withHeader("Idempotency-Key", equalTo("key-1"))
                .withRequestBody(
                        equalToJson("{\"toBankCode\":\"088\",\"toAccountNumber\":\"100-0000000002\",\"amount\":700}")));
    }

    @Test
    void 상대_은행이_처리하지_못한_송금은_422_INTERBANK_TRANSFER_REJECTED() {
        interbankService.stubFor(post("/internal/accounts/" + ACCOUNT + "/interbank-transfers")
                .willReturn(okJson(success(interbankTransfer("FAILED")))));

        assertThat(JsonPath.<String>read(interbankTransfer(422), "$.code")).isEqualTo("INTERBANK_TRANSFER_REJECTED");
    }

    @Test
    void 같은_송금이_처리_중이면_409를_그대로_준다() {
        interbankService.stubFor(post("/internal/accounts/" + ACCOUNT + "/interbank-transfers")
                .willReturn(failure(409, "INTERBANK_TRANSFER_IN_PROGRESS")));

        assertThat(JsonPath.<String>read(interbankTransfer(409), "$.code")).isEqualTo("INTERBANK_TRANSFER_IN_PROGRESS");
    }

    private static final String ACCOUNT_JSON = "{\"accountNumber\":\"" + ACCOUNT + "\",\"ownerName\":\"홍길동\","
            + "\"balance\":1000,\"status\":\"ACTIVE\",\"openedAt\":\"2026-12-08T00:00:00Z\"}";

    private static String success(String data) {
        return "{\"code\":\"SUCCESS\",\"message\":\"success\",\"data\":" + data + "}";
    }

    private static ResponseDefinitionBuilder failure(int status, String code) {
        return aResponse()
                .withStatus(status)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"code\":\"" + code + "\",\"message\":\"x\",\"data\":null}");
    }

    private static String interbankTransfer(String status) {
        return "{\"transactionId\":\"3f1c2f4e-0000-4000-8000-000000000009\",\"status\":\"" + status
                + "\",\"amount\":700,\"requestedAt\":\"2026-12-08T01:00:00Z\"}";
    }

    private String deposit(String key, int expectedStatus) {
        return restTestClient
                .post()
                .uri("/api/accounts/{no}/deposits", ACCOUNT)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("amount", 1000))
                .exchange()
                .expectStatus()
                .isEqualTo(expectedStatus)
                .returnResult(String.class)
                .getResponseBody();
    }

    private String interbankTransfer(int expectedStatus) {
        return restTestClient
                .post()
                .uri("/api/accounts/{no}/interbank-transfers", ACCOUNT)
                .header("Idempotency-Key", "key-1")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("toBankCode", "088", "toAccountNumber", "100-0000000002", "amount", 700))
                .exchange()
                .expectStatus()
                .isEqualTo(expectedStatus)
                .returnResult(String.class)
                .getResponseBody();
    }

    // query 는 "?size=3&cursor=..." 모양. 커서는 Base64URL 이라 인코딩 없이 붙인다
    private String transactions(String account, String query, int expectedStatus) {
        return restTestClient
                .get()
                .uri("/api/accounts/" + account + "/transactions" + query)
                .exchange()
                .expectStatus()
                .isEqualTo(expectedStatus)
                .returnResult(String.class)
                .getResponseBody();
    }
}
