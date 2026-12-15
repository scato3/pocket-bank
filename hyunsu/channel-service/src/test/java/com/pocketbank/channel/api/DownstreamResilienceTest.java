package com.pocketbank.channel.api;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.jayway.jsonpath.JsonPath;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.channel.auth.AccessTokens;
import com.pocketbank.shared.ErrorReporter;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.sentry.SentryLevel;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;

// 내부 서비스가 느리거나 죽었을 때 채널계가 요청 스레드를 쥐고 기다리지 않는지 본다. 서킷·상한 기준은 테스트에서만 작게 둔다
// Resilience4j 를 DEBUG 로 켜 둔다. 운영에서 누가 켜도 계좌번호가 로그에 남지 않아야 한다
@Import(TestcontainersConfiguration.class)
@SpringBootTest(
        webEnvironment = RANDOM_PORT,
        properties = {
            "resilience4j.circuitbreaker.instances.account-service.sliding-window-size=4",
            "resilience4j.circuitbreaker.instances.account-service.minimum-number-of-calls=4",
            "resilience4j.circuitbreaker.instances.account-service.wait-duration-in-open-state=2s",
            "resilience4j.circuitbreaker.instances.account-service.permitted-number-of-calls-in-half-open-state=1",
            "resilience4j.bulkhead.instances.interbank-service.max-concurrent-calls=1",
            "logging.level.io.github.resilience4j=DEBUG"
        })
@AutoConfigureRestTestClient
@ExtendWith(OutputCaptureExtension.class)
class DownstreamResilienceTest {

    static final String ACCOUNT = "100-0000000001";
    static final String TRANSACTIONS = "/internal/accounts/" + ACCOUNT + "/transactions";
    static final String DEPOSITS = "/internal/accounts/" + ACCOUNT + "/deposits";
    static final String INTERBANK_TRANSFERS = "/internal/accounts/" + ACCOUNT + "/interbank-transfers";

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
        registry.add("pocketbank.account-service.read-timeout", () -> "1s");
        registry.add("pocketbank.interbank-service.base-url", interbankService::baseUrl);
        registry.add("pocketbank.interbank-service.read-timeout", () -> "3s");
    }

    @Autowired
    RestTestClient restTestClient;

    @Autowired
    AccessTokens accessTokens;

    @BeforeEach
    void logIn() {
        restTestClient = restTestClient
                .mutate()
                .defaultHeader(
                        HttpHeaders.AUTHORIZATION, "Bearer " + accessTokens.issue(UUID.randomUUID(), Instant.now()))
                .build();
    }

    @Autowired
    CircuitBreakerRegistry circuitBreakers;

    @MockitoBean
    ErrorReporter errorReporter;

    // 컨텍스트를 재사용해 앞 테스트의 호출 기록이 서킷 창에 남는다
    @BeforeEach
    void 서킷_비우기() {
        circuitBreakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
    }

    @Test
    void 계정계가_계속_늦으면_더_부르지_않고_바로_503이고_회복되면_다시_부른다(CapturedOutput output) {
        accountService.stubFor(get(urlPathEqualTo(TRANSACTIONS))
                .willReturn(okJson(transactions()).withFixedDelay(2000)));
        for (int i = 0; i < 4; i++) {
            assertThat(code(history())).isEqualTo("OUTCOME_UNKNOWN");
        }

        long started = System.nanoTime();
        EntityExchangeResult<String> rejected = history();
        long elapsedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();

        assertThat(code(rejected)).isEqualTo("SERVICE_BUSY");
        assertThat(rejected.getResponseHeaders().getFirst("Retry-After")).isEqualTo("2");
        assertThat(elapsedMillis).as("읽기 상한(1초)을 기다리지 않는다").isLessThan(500);
        assertThat(code(deposit("key-1"))).isEqualTo("SERVICE_BUSY");
        accountService.verify(4, getRequestedFor(urlPathEqualTo(TRANSACTIONS)));
        accountService.verify(0, postRequestedFor(urlPathEqualTo(DEPOSITS)));

        Awaitility.await().pollDelay(Duration.ofMillis(2100)).until(() -> true);
        assertThat(code(history())).isEqualTo("OUTCOME_UNKNOWN");
        accountService.verify(5, getRequestedFor(urlPathEqualTo(TRANSACTIONS)));
        verify(errorReporter, times(1))
                .reportAlert(
                        "downstream circuit opened",
                        SentryLevel.ERROR,
                        "downstream-circuit-open:account-service",
                        Map.of("service", "account-service"));

        accountService.stubFor(get(urlPathEqualTo(TRANSACTIONS)).willReturn(okJson(transactions())));
        Awaitility.await()
                .atMost(Duration.ofSeconds(4))
                .untilAsserted(() -> assertThat(history().getStatus().value()).isEqualTo(200));
        verify(errorReporter, times(1)).reportAlert(anyString(), any(), anyString(), any());
        assertThat(output.getAll()).doesNotContain(ACCOUNT);
    }

    @Test
    void 받는_쪽_5xx는_그쪽이_알렸으니_다시_알리지_않고_응답이_없으면_알린다() {
        accountService.stubFor(
                post(urlPathEqualTo(DEPOSITS)).willReturn(aResponse().withStatus(500)));
        assertThat(code(deposit("key-1"))).isEqualTo("OUTCOME_UNKNOWN");
        verify(errorReporter, never()).reportHttpUnexpected(any(), any());

        accountService.stubFor(
                post(urlPathEqualTo(DEPOSITS)).willReturn(okJson(success("{}")).withFixedDelay(2000)));
        assertThat(code(deposit("key-2"))).isEqualTo("OUTCOME_UNKNOWN");
        verify(errorReporter, times(1)).reportHttpUnexpected(any(), any());
    }

    @Test
    void 업무_거절이_이어져도_서킷은_열리지_않는다() {
        accountService.stubFor(post(urlPathEqualTo("/internal/accounts/" + ACCOUNT + "/withdrawals"))
                .willReturn(aResponse()
                        .withStatus(422)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":\"INSUFFICIENT_BALANCE\",\"message\":\"잔액이 부족합니다\",\"data\":null}")));

        for (int i = 0; i < 5; i++) {
            assertThat(code(withdraw("key-" + i))).isEqualTo("INSUFFICIENT_BALANCE");
        }

        accountService.verify(5, postRequestedFor(urlPathEqualTo("/internal/accounts/" + ACCOUNT + "/withdrawals")));
    }

    @Test
    void 대외계_동시_호출이_상한에_차면_다음_송금은_기다리지_않고_503이고_서킷은_세지_않는다() throws Exception {
        interbankService.stubFor(post(urlPathEqualTo(INTERBANK_TRANSFERS))
                .willReturn(okJson(success("{\"transactionId\":\"3f1c2f4e-0000-4000-8000-000000000001\","
                                + "\"status\":\"SUCCEEDED\",\"amount\":700,\"requestedAt\":\"2026-12-09T00:00:00Z\"}"))
                        .withFixedDelay(1000)));
        CompletableFuture<EntityExchangeResult<String>> slow = CompletableFuture.supplyAsync(() -> transfer("key-1"));
        Awaitility.await()
                .atMost(Duration.ofSeconds(2))
                .until(() -> interbankService
                                .findAll(postRequestedFor(urlPathEqualTo(INTERBANK_TRANSFERS)))
                                .size()
                        == 1);

        long started = System.nanoTime();
        EntityExchangeResult<String> rejected = transfer("key-2");
        long elapsedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();

        assertThat(code(rejected)).isEqualTo("SERVICE_BUSY");
        assertThat(rejected.getResponseHeaders().getFirst("Retry-After")).isEqualTo("1");
        assertThat(elapsedMillis).as("앞 송금이 끝나기를 기다리지 않는다").isLessThan(500);
        assertThat(slow.get(5, TimeUnit.SECONDS).getStatus().value()).isEqualTo(200);
        interbankService.verify(1, postRequestedFor(urlPathEqualTo(INTERBANK_TRANSFERS)));
        assertThat(circuitBreakers
                        .circuitBreaker("interbank-service")
                        .getMetrics()
                        .getNumberOfBufferedCalls())
                .as("보내지 않은 호출은 서킷 창에 넣지 않는다")
                .isEqualTo(1);
    }

    private EntityExchangeResult<String> history() {
        return restTestClient
                .get()
                .uri("/api/accounts/{no}/transactions", ACCOUNT)
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    private EntityExchangeResult<String> deposit(String key) {
        return postJson("/api/accounts/{no}/deposits", key, Map.of("amount", 1000));
    }

    private EntityExchangeResult<String> withdraw(String key) {
        return postJson("/api/accounts/{no}/withdrawals", key, Map.of("amount", 1000));
    }

    private EntityExchangeResult<String> transfer(String key) {
        return postJson(
                "/api/accounts/{no}/interbank-transfers",
                key,
                Map.of("toBankCode", "088", "toAccountNumber", "200-0000000002", "amount", 700));
    }

    private EntityExchangeResult<String> postJson(String uri, String key, Object body) {
        return restTestClient
                .post()
                .uri(uri, ACCOUNT)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    private static String code(EntityExchangeResult<String> result) {
        return JsonPath.read(result.getResponseBody(), "$.code");
    }

    private static String transactions() {
        return success("{\"items\":[],\"nextCursor\":null}");
    }

    private static String success(String data) {
        return "{\"code\":\"SUCCESS\",\"message\":\"성공\",\"data\":" + data + "}";
    }
}
