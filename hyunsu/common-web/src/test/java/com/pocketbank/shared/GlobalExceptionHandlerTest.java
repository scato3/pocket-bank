package com.pocketbank.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

// 실제 API 로는 예상 못 한 오류를 일으키기 어려워, 일부러 예외를 던지는 테스트 전용 컨트롤러로 확인한다
@WebMvcTest(GlobalExceptionHandlerTest.FailingController.class)
@Import({GlobalExceptionHandlerTest.FailingController.class, ErrorReporter.class})
class GlobalExceptionHandlerTest {

    static final String ACCOUNT_NUMBER = "100-1234567890";

    @Autowired
    MockMvcTester mockMvc;

    @Test
    void 예상_못_한_오류는_500과_고정_문구_traceId만_준다() {
        MvcTestResult result =
                mockMvc.get().uri("/test/accounts/{no}/fail", ACCOUNT_NUMBER).exchange();

        assertThat(result)
                .hasStatus(HttpStatus.INTERNAL_SERVER_ERROR)
                .hasContentTypeCompatibleWith(MediaType.APPLICATION_JSON);
        assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("INTERNAL_ERROR");
        assertThat(result).bodyJson().extractingPath("$.message").isEqualTo("일시적인 오류가 발생했습니다");
        assertThat(result)
                .bodyJson()
                .extractingPath("$.data.traceId")
                .asString()
                .matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
        assertThat(result).bodyText().doesNotContain("SELECT").doesNotContain(ACCOUNT_NUMBER);
    }

    @Test
    void 업무_오류는_ErrorCode의_상태와_코드로_응답한다() {
        MvcTestResult result = mockMvc.get()
                .uri("/test/accounts/{no}/business-error", ACCOUNT_NUMBER)
                .exchange();

        assertThat(result).hasStatus(HttpStatus.NOT_FOUND).hasContentTypeCompatibleWith(MediaType.APPLICATION_JSON);
        assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(result).bodyJson().extractingPath("$.message").isEqualTo("계좌를 찾을 수 없습니다");
        assertThat(result).bodyJson().extractingPath("$.data").isNull();
        assertThat(result).bodyText().doesNotContain(ACCOUNT_NUMBER);
    }

    @Test
    void 락_대기_초과는_409_CONCURRENT_TRANSACTION이고_다시_시도하라고_안내한다() {
        MvcTestResult result = mockMvc.get()
                .uri("/test/accounts/{no}/lock-timeout", ACCOUNT_NUMBER)
                .exchange();

        assertThat(result).hasStatus(HttpStatus.CONFLICT).hasContentTypeCompatibleWith(MediaType.APPLICATION_JSON);
        assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("CONCURRENT_TRANSACTION");
        assertThat(result).bodyJson().extractingPath("$.message").isEqualTo("처리 중인 다른 거래가 있습니다. 잠시 후 다시 시도해 주세요");
        assertThat(result).bodyJson().extractingPath("$.data").isNull(); // 서버 오류가 아니라 traceId 가 없다
        assertThat(result).bodyText().doesNotContain("SELECT").doesNotContain(ACCOUNT_NUMBER);
    }

    @Test
    void DB_시간_초과는_503_SERVICE_BUSY이고_다시_시도하라고_안내한다() {
        for (String kind : new String[] {"query-timeout", "transaction-timeout"}) {
            MvcTestResult result = mockMvc.get()
                    .uri("/test/accounts/{no}/{kind}", ACCOUNT_NUMBER, kind)
                    .exchange();

            assertThat(result)
                    .hasStatus(HttpStatus.SERVICE_UNAVAILABLE)
                    .hasContentTypeCompatibleWith(MediaType.APPLICATION_JSON);
            assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("SERVICE_BUSY");
            assertThat(result).bodyJson().extractingPath("$.data").isNull();
            assertThat(result).bodyText().doesNotContain("SELECT").doesNotContain(ACCOUNT_NUMBER);
        }
    }

    @Test
    void 다른_서비스가_답하지_않으면_503_OUTCOME_UNKNOWN이고_주소를_응답에_싣지_않는다() {
        MvcTestResult result = mockMvc.get()
                .uri("/test/accounts/{no}/downstream-timeout", ACCOUNT_NUMBER)
                .exchange();

        assertThat(result).hasStatus(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("OUTCOME_UNKNOWN");
        assertThat(result).bodyText().doesNotContain("account-service").doesNotContain(ACCOUNT_NUMBER);
    }

    @Test
    void 받는_쪽_5xx는_그쪽이_보냈으니_Sentry로_보내지_않는다() {
        ErrorReporter reporter = mock(ErrorReporter.class);

        new GlobalExceptionHandler(reporter)
                .handleServiceUnavailable(new HttpServerErrorException(HttpStatus.INTERNAL_SERVER_ERROR));

        verifyNoInteractions(reporter);
    }

    @Test
    void 응답을_못_받거나_읽지_못한_것은_받는_쪽에_기록이_없어_Sentry로_보낸다() {
        ErrorReporter reporter = mock(ErrorReporter.class);
        GlobalExceptionHandler handler = new GlobalExceptionHandler(reporter);
        ResourceAccessException timeout = new ResourceAccessException("timeout");
        HttpClientErrorException unrecognized =
                new HttpClientErrorException(HttpStatus.NOT_FOUND, "unrecognized client error");

        handler.handleServiceUnavailable(timeout);
        handler.handleServiceUnavailable(unrecognized);

        verify(reporter).reportHttpUnexpected(eq(timeout), any());
        verify(reporter).reportHttpUnexpected(eq(unrecognized), any());
    }

    @Test
    void DB_시간_초과는_Sentry로_보내지_않는다() {
        ErrorReporter reporter = mock(ErrorReporter.class);
        GlobalExceptionHandler handler = new GlobalExceptionHandler(reporter);

        handler.handleDbTimeout(new QueryTimeoutException("SELECT 1"));
        handler.handleDbTimeout(new TransactionTimedOutException("deadline"));

        verifyNoInteractions(reporter);
    }

    @Test
    void 요청_검증_오류는_400_INVALID_REQUEST() {
        MvcTestResult result = mockMvc.post()
                .uri("/test/accounts/{no}", ACCOUNT_NUMBER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}")
                .exchange();

        assertThat(result).hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("INVALID_REQUEST");
        assertThat(result).bodyJson().extractingPath("$.message").isEqualTo("요청 형식이 올바르지 않습니다");
        assertThat(result).bodyJson().extractingPath("$.data").isNull();
        assertThat(result).bodyText().doesNotContain(ACCOUNT_NUMBER);
    }

    @Test
    void 없는_경로는_404_NOT_FOUND이고_요청_경로가_실리지_않는다() {
        // 경로 오타(account ↔ accounts)
        MvcTestResult result = mockMvc.post()
                .uri("/test/account/{no}/deposits", ACCOUNT_NUMBER)
                .exchange();

        assertThat(result).hasStatus(HttpStatus.NOT_FOUND);
        assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("NOT_FOUND");
        assertThat(result).bodyText().doesNotContain(ACCOUNT_NUMBER);
    }

    @Test
    void 지원하지_않는_메서드는_405와_Allow_헤더를_그대로_준다() {
        MvcTestResult result =
                mockMvc.get().uri("/test/accounts/{no}", ACCOUNT_NUMBER).exchange();

        assertThat(result).hasStatus(HttpStatus.METHOD_NOT_ALLOWED).hasHeader(HttpHeaders.ALLOW, "POST");
        assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("METHOD_NOT_ALLOWED");
    }

    @Test
    void Spring_기본_예외가_500이어도_traceId를_준다() {
        // 경로에 없는 @PathVariable 은 서버 코드 버그라 Spring 이 500(MissingPathVariableException)으로 처리한다
        MvcTestResult result = mockMvc.get().uri("/test/missing-path-variable").exchange();

        assertThat(result).hasStatus(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("INTERNAL_ERROR");
        assertThat(result).bodyJson().extractingPath("$.data.traceId").isNotNull();
    }

    @Test
    void JSON이_아닌_Accept로_요청해도_실패_응답은_JSON으로_나간다() {
        MvcTestResult result = mockMvc.get()
                .uri("/test/accounts/{no}/fail", ACCOUNT_NUMBER)
                .accept(MediaType.TEXT_PLAIN)
                .exchange();

        assertThat(result)
                .hasStatus(HttpStatus.INTERNAL_SERVER_ERROR)
                .hasContentTypeCompatibleWith(MediaType.APPLICATION_JSON);
        assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("INTERNAL_ERROR");
    }

    @RestController
    static class FailingController {

        @GetMapping("/test/missing-path-variable")
        void missingPathVariable(@PathVariable String no) {}

        @GetMapping("/test/accounts/{no}/fail")
        void fail(@PathVariable String no) {
            throw new IllegalStateException("SELECT * FROM accounts WHERE account_number = '" + no + "'");
        }

        // 실제 락 대기 초과(AccountConcurrencyTest)에서 Spring 이 던지는 예외와 같은 종류
        @GetMapping("/test/accounts/{no}/lock-timeout")
        void lockTimeout(@PathVariable String no) {
            throw new CannotAcquireLockException(
                    "SELECT ... FROM accounts WHERE account_number = '" + no + "' for no key update");
        }

        // 실제 시간 초과(DbTimeoutTest)에서 Spring 이 던지는 예외와 같은 종류
        @GetMapping("/test/accounts/{no}/query-timeout")
        void queryTimeout(@PathVariable String no) {
            throw new QueryTimeoutException("UPDATE accounts SET balance = ... WHERE account_number = '" + no + "'");
        }

        @GetMapping("/test/accounts/{no}/transaction-timeout")
        void transactionTimeout(@PathVariable String no) {
            throw new TransactionTimedOutException("Transaction timed out: deadline was " + no);
        }

        @GetMapping("/test/accounts/{no}/downstream-timeout")
        void downstreamTimeout(@PathVariable String no) {
            throw new ResourceAccessException("I/O error on POST http://account-service/internal/accounts/" + no);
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
