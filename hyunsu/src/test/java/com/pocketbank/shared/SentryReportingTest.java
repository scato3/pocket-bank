package com.pocketbank.shared;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import com.jayway.jsonpath.JsonPath;
import com.pocketbank.TestcontainersConfiguration;
import io.sentry.Hint;
import io.sentry.ITransportFactory;
import io.sentry.Sentry;
import io.sentry.SentryEnvelope;
import io.sentry.SentryEnvelopeItem;
import io.sentry.SentryItemType;
import io.sentry.transport.ITransport;
import io.sentry.transport.RateLimiter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.http.MediaType;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

// 가짜 DSN 으로 SDK 를 켜고 이벤트는 가짜 전송기에 모은다. 전송기에는 beforeSend 를 거친 최종 이벤트가 닿는다
@SpringBootTest(webEnvironment = RANDOM_PORT, properties = "sentry.dsn=https://public@sentry.invalid/1")
@Import({
    TestcontainersConfiguration.class,
    SentryReportingTest.FailingController.class,
    SentryReportingTest.CapturingTransportConfig.class
})
@AutoConfigureRestTestClient
class SentryReportingTest {

    static final String ACCOUNT_NUMBER = "100-24681357";
    static final String MEMO = "qwerty-memo-secret";
    static final String HEADER_VALUE = "header-secret-value";

    @Autowired
    RestTestClient restTestClient;

    @Autowired
    CapturingTransport transport;

    @Autowired
    ErrorReporter errorReporter;

    @Autowired
    TaskScheduler taskScheduler;

    @BeforeEach
    void clear() {
        transport.events.clear();
    }

    @Test
    void 예상_못_한_오류는_한_건만_가고_응답과_같은_추적_ID가_태그로_붙는다() {
        String traceId = failTraceId();

        assertThat(transport.events).hasSize(1);
        String event = transport.events.getFirst();
        assertThat(JsonPath.<String>read(event, "$.tags.traceId")).isEqualTo(traceId);
        assertThat(JsonPath.<List<String>>read(event, "$.exception.values[*].type"))
                .contains("IllegalStateException", "SQLException");
    }

    @Test
    void 이벤트에_입력값과_요청_정보가_없다() {
        failTraceId();

        String event = transport.events.getFirst();
        assertThat(event)
                .doesNotContain(ACCOUNT_NUMBER)
                .doesNotContain(MEMO)
                .doesNotContain(HEADER_VALUE)
                .doesNotContain("SELECT");
        assertThat(JsonPath.<Map<String, Object>>read(event, "$.request"))
                .containsOnly(Map.entry("method", "GET"), Map.entry("url", "/test/accounts/{no}/fail"));
        assertThat(JsonPath.<String>read(event, "$.transaction")).isEqualTo("GET /test/accounts/{no}/fail");
        assertThat(JsonPath.<List<Object>>read(event, "$.exception.values[*].value"))
                .isEmpty();
        assertThat(event).doesNotContain("\"breadcrumbs\"");
    }

    @Test
    void 요청_밖에서_보낸_이벤트도_입력값_없이_간다() {
        // 요청 밖 스레드가 처리하지 못한 예외는 SDK 가 직접 보낸다. 테스트 스레드에는 HTTP 요청 문맥이 없다
        Sentry.captureException(new IllegalStateException("account " + ACCOUNT_NUMBER));

        assertThat(transport.events).hasSize(1);
        String event = transport.events.getFirst();
        assertThat(event).doesNotContain(ACCOUNT_NUMBER).doesNotContain("\"request\"");
    }

    @Test
    void 예약_작업이_던진_예외도_입력값_없이_간다() {
        taskScheduler.schedule(
                () -> {
                    throw new IllegalStateException("account " + ACCOUNT_NUMBER);
                },
                Instant.now());

        await().atMost(Duration.ofSeconds(5)).until(() -> !transport.events.isEmpty());
        String event = transport.events.getFirst();
        assertThat(JsonPath.<List<String>>read(event, "$.exception.values[*].type"))
                .containsExactly("IllegalStateException");
        assertThat(event).doesNotContain(ACCOUNT_NUMBER).doesNotContain("\"request\"");
    }

    @Test
    void 대사_불일치는_건수만_ERROR_로_보내고_한_이슈로_묶는다() {
        errorReporter.reportLedgerMismatch(3);

        assertThat(transport.events).hasSize(1);
        String event = transport.events.getFirst();
        assertThat(JsonPath.<String>read(event, "$.level")).isEqualTo("error");
        assertThat(JsonPath.<String>read(event, "$.message.formatted")).isEqualTo("ledger balance mismatch");
        assertThat(JsonPath.<String>read(event, "$.tags.mismatchCount")).isEqualTo("3");
        assertThat(JsonPath.<List<String>>read(event, "$.fingerprint")).containsExactly("ledger-balance-mismatch");
    }

    @Test
    void 불균형_전표는_건수만_ERROR_로_보내고_한_이슈로_묶는다() {
        errorReporter.reportUnbalancedJournalEntries(2);

        assertThat(transport.events).hasSize(1);
        String event = transport.events.getFirst();
        assertThat(JsonPath.<String>read(event, "$.level")).isEqualTo("error");
        assertThat(JsonPath.<String>read(event, "$.message.formatted")).isEqualTo("journal entries unbalanced");
        assertThat(JsonPath.<String>read(event, "$.tags.unbalancedCount")).isEqualTo("2");
        assertThat(JsonPath.<List<String>>read(event, "$.fingerprint")).containsExactly("journal-entry-unbalanced");
    }

    @Test
    void 마감_막힘은_날짜와_건수를_ERROR_로_보내고_한_이슈로_묶는다() {
        errorReporter.reportClosingBlocked(LocalDate.of(2026, 12, 4), 2);

        assertThat(transport.events).hasSize(1);
        String event = transport.events.getFirst();
        assertThat(JsonPath.<String>read(event, "$.level")).isEqualTo("error");
        assertThat(JsonPath.<String>read(event, "$.message.formatted")).isEqualTo("daily closing blocked");
        assertThat(JsonPath.<String>read(event, "$.tags.businessDate")).isEqualTo("2026-12-04");
        assertThat(JsonPath.<String>read(event, "$.tags.unbalancedCount")).isEqualTo("2");
        assertThat(JsonPath.<List<String>>read(event, "$.fingerprint")).containsExactly("daily-closing-blocked");
    }

    @Test
    void 내년_휴일_누락은_WARNING_으로_보내고_한_이슈로_묶는다() {
        errorReporter.reportMissingHolidays(2028);

        assertThat(transport.events).hasSize(1);
        String event = transport.events.getFirst();
        assertThat(JsonPath.<String>read(event, "$.level")).isEqualTo("warning");
        assertThat(JsonPath.<String>read(event, "$.message.formatted")).isEqualTo("holidays missing for next year");
        assertThat(JsonPath.<String>read(event, "$.tags.holidayYear")).isEqualTo("2028");
        assertThat(JsonPath.<List<String>>read(event, "$.fingerprint")).containsExactly("holidays-missing");
    }

    @Test
    void 업무_오류_요청_검증_오류_락_충돌은_보내지_않는다() {
        // 응답 code 까지 본다. 경로가 틀려 404 가 나도 이벤트는 0건이라, 상태만 보면 아무것도 검증하지 않고 통과한다
        expectCode(restTestClient.get().uri("/test/accounts/{no}/business-error", ACCOUNT_NUMBER), "ACCOUNT_NOT_FOUND");
        expectCode(
                restTestClient
                        .post()
                        .uri("/test/accounts/{no}", ACCOUNT_NUMBER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{}"),
                "INVALID_REQUEST");
        expectCode(
                restTestClient.get().uri("/test/accounts/{no}/lock-timeout", ACCOUNT_NUMBER), "CONCURRENT_TRANSACTION");

        assertThat(transport.events).isEmpty();
    }

    private static void expectCode(RestTestClient.RequestHeadersSpec<?> request, String code) {
        request.exchange().expectBody().jsonPath("$.code").isEqualTo(code);
    }

    private String failTraceId() {
        return restTestClient
                .get()
                .uri("/test/accounts/{no}/fail?memo={memo}", ACCOUNT_NUMBER, MEMO)
                .header("X-Customer-Note", HEADER_VALUE)
                .exchange()
                .expectStatus()
                .isEqualTo(500)
                .returnResult(String.class)
                .getResponseHeaders()
                .getFirst("X-Trace-Id");
    }

    static class CapturingTransport implements ITransport {

        final List<String> events = new CopyOnWriteArrayList<>();

        @Override
        public void send(SentryEnvelope envelope, Hint hint) {
            for (SentryEnvelopeItem item : envelope.getItems()) {
                SentryItemType type = item.getHeader().getType();
                if (type == SentryItemType.Event) {
                    try {
                        events.add(new String(item.getData(), UTF_8));
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
        }

        @Override
        public void flush(long timeoutMillis) {}

        @Override
        public RateLimiter getRateLimiter() {
            return null;
        }

        @Override
        public void close(boolean isRestarting) {}

        @Override
        public void close() {}
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class CapturingTransportConfig {

        @Bean
        CapturingTransport capturingTransport() {
            return new CapturingTransport();
        }

        @Bean
        ITransportFactory capturingTransportFactory(CapturingTransport transport) {
            return (options, requestDetails) -> transport;
        }
    }

    @RestController
    static class FailingController {

        // SQL 오류 메시지에는 바인딩 값이 들어간다(PostgreSQL 의 "Detail: Key (...)=(...)" 등)
        @GetMapping("/test/accounts/{no}/fail")
        void fail(@PathVariable String no) {
            throw new IllegalStateException(
                    "SELECT * FROM accounts WHERE account_number = '" + no + "'",
                    new SQLException("Detail: Key (account_number)=(" + no + ") already exists."));
        }

        @GetMapping("/test/accounts/{no}/lock-timeout")
        void lockTimeout(@PathVariable String no) {
            throw new CannotAcquireLockException("SELECT ... WHERE account_number = '" + no + "'");
        }

        @GetMapping("/test/accounts/{no}/business-error")
        void businessError(@PathVariable String no) {
            throw new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND);
        }

        @PostMapping("/test/accounts/{no}")
        void post(@PathVariable String no, @Valid @RequestBody Body body) {}

        record Body(@NotNull Integer amount) {}
    }
}
