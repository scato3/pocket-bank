package com.pocketbank.shared;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import com.jayway.jsonpath.JsonPath;
import com.pocketbank.TestcontainersConfiguration;
import io.sentry.Hint;
import io.sentry.ITransportFactory;
import io.sentry.Sentry;
import io.sentry.SentryEnvelope;
import io.sentry.SentryEnvelopeItem;
import io.sentry.SentryItemType;
import io.sentry.UncaughtExceptionHandlerIntegration;
import io.sentry.transport.ITransport;
import io.sentry.transport.RateLimiter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

// 실제로 보내지 않고 가짜 전송기에 모은다. 전송기에 닿는 건 beforeSend(SentryEventScrubber)까지 거친 최종 이벤트다
// 추적·Breadcrumb 를 일부러 켠다. 운영에서 켜져도 막히는지 본다
@SpringBootTest(
        webEnvironment = RANDOM_PORT,
        properties = {
            "sentry.dsn=https://public@sentry.invalid/1",
            "sentry.traces-sample-rate=1.0",
            "sentry.max-breadcrumbs=100"
        })
@Import({
    TestcontainersConfiguration.class,
    SentryReportingTest.FailingController.class,
    SentryReportingTest.CapturingTransportConfig.class
})
@AutoConfigureRestTestClient
@Tag("sentry")
class SentryReportingTest {

    static final String ACCOUNT_NUMBER = "100-24681357";
    static final String MEMO = "qwerty-memo-secret";
    static final String HEADER_VALUE = "header-secret-value";

    @Autowired
    RestTestClient restTestClient;

    @Autowired
    CapturingTransport transport;

    @BeforeEach
    void clear() {
        transport.events.clear();
        transport.otherItems.clear();
        transport.headers.clear();
        transport.failing = false;
    }

    @Test
    void 예상_못_한_오류는_한_건만_가고_응답과_같은_추적_ID가_태그로_붙는다() {
        String traceId = failTraceId();

        assertThat(transport.events).hasSize(1);
        String event = transport.events.getFirst();
        assertThat(JsonPath.<String>read(event, "$.tags.traceId")).isEqualTo(traceId);
        assertThat(JsonPath.<String>read(event, "$.tags.report_source")).isEqualTo("http_unexpected");
        assertThat(JsonPath.<Map<String, String>>read(event, "$.tags")).containsOnlyKeys("traceId", "report_source");
        // 원인 체인까지 예외 종류와 스택은 남는다. 무엇이 터졌는지는 알 수 있다
        assertThat(JsonPath.<List<String>>read(event, "$.exception.values[*].type"))
                .contains("IllegalStateException", "SQLException");
    }

    @Test
    void 이벤트에_입력값과_요청_정보가_없다() {
        failTraceId();

        String event = transport.events.getFirst();
        // 계좌번호(경로)·쿼리·헤더 값·예외 메시지(원인의 SQL 포함)가 어디에도 없다
        assertThat(event)
                .doesNotContain(ACCOUNT_NUMBER)
                .doesNotContain(MEMO)
                .doesNotContain(HEADER_VALUE)
                .doesNotContain("SELECT");
        // 요청은 메서드와 경로 패턴만
        assertThat(JsonPath.<Map<String, Object>>read(event, "$.request"))
                .containsOnly(Map.entry("method", "GET"), Map.entry("url", "/test/accounts/{no}/fail"));
        assertThat(JsonPath.<String>read(event, "$.transaction")).isEqualTo("GET /test/accounts/{no}/fail");
        assertThat(JsonPath.<List<Object>>read(event, "$.exception.values[*].value"))
                .isEmpty();
        assertThat(event)
                .doesNotContain("\"breadcrumbs\"")
                .doesNotContain("\"user\"")
                .doesNotContain("\"modules\"");
        // 오류 이벤트 말고는(트랜잭션 등) 보내지 않는다
        assertThat(transport.otherItems).isEmpty();
    }

    @Test
    void 업무_오류_요청_검증_오류_락_충돌은_보내지_않는다() {
        // 정상 거절·혼잡이다. 보내면 진짜 장애 알림을 뒤덮는다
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
        assertThat(transport.otherItems).isEmpty();
    }

    @Test
    void 클라이언트가_보낸_추적_헤더의_값은_보내지_않는다() {
        // trace_id 와 public_key 가 함께 있어야 헤더에 실린다(확인: Baggage.toTraceContext)
        restTestClient
                .get()
                .uri("/test/accounts/{no}/fail", ACCOUNT_NUMBER)
                .header("sentry-trace", "0123456789abcdef0123456789abcdef-0123456789abcdef-1")
                .header(
                        "baggage",
                        "sentry-trace_id=0123456789abcdef0123456789abcdef,sentry-public_key=public,sentry-user_id="
                                + MEMO + ",sentry-transaction=" + ACCOUNT_NUMBER)
                .exchange()
                .expectStatus()
                .isEqualTo(500);

        assertThat(transport.headers).hasSize(1);
        assertThat(transport.headers.getFirst())
                .doesNotContain(MEMO)
                .doesNotContain(ACCOUNT_NUMBER)
                .doesNotContain("0123456789abcdef0123456789abcdef");
    }

    @Test
    void SDK가_스스로_모은_이벤트는_보내지_않는다() {
        // 보고 출처(report_source)가 없는 이벤트. 자동 수집기나 다른 라이브러리가 부르는 경우다
        Sentry.captureException(new IllegalStateException(ACCOUNT_NUMBER));

        assertThat(transport.events).isEmpty();
        // 죽은 스레드의 예외를 모으는 통합은 아예 켜지 않는다
        assertThat(Thread.getDefaultUncaughtExceptionHandler() instanceof UncaughtExceptionHandlerIntegration)
                .isFalse();
    }

    @Test
    void 전송이_실패해도_오류_응답은_그대로_나간다() {
        transport.failing = true;

        restTestClient
                .get()
                .uri("/test/accounts/{no}/fail", ACCOUNT_NUMBER)
                .exchange()
                .expectStatus()
                .isEqualTo(500)
                .expectHeader()
                .exists("X-Trace-Id")
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("INTERNAL_ERROR")
                .jsonPath("$.data.traceId")
                .exists();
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
        // 오류 이벤트가 아닌 것(트랜잭션 등). 버린 건수만 담는 클라이언트 리포트는 개인정보가 없어 뺀다
        final List<SentryItemType> otherItems = new CopyOnWriteArrayList<>();
        // 오류 이벤트가 담긴 봉투의 헤더(JSON)
        final List<String> headers = new CopyOnWriteArrayList<>();
        volatile boolean failing;

        @Override
        public void send(SentryEnvelope envelope, Hint hint) {
            if (failing) {
                throw new IllegalStateException("sentry transport down");
            }
            if (envelope.getHeader().getEventId() != null) {
                StringWriter header = new StringWriter();
                try {
                    Sentry.getCurrentScopes().getOptions().getSerializer().serialize(envelope.getHeader(), header);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                headers.add(header.toString());
            }
            for (SentryEnvelopeItem item : envelope.getItems()) {
                SentryItemType type = item.getHeader().getType();
                if (type == SentryItemType.Event) {
                    try {
                        events.add(new String(item.getData(), UTF_8));
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                } else if (type != SentryItemType.ClientReport) {
                    otherItems.add(type);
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
            // 나중에 누가 scope 에 입력값을 실어도 나가지 않는지 본다
            Sentry.configureScope(scope -> {
                scope.setTag("customer", no);
                scope.setExtra("memo", no);
                scope.setContexts("customer", Map.of("account", no));
                scope.setFingerprint(List.of(no));
            });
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
