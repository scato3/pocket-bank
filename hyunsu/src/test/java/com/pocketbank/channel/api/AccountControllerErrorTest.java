package com.pocketbank.channel.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;

import com.pocketbank.account.AccountApi;
import com.pocketbank.shared.ErrorReporter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

// 서버 버그는 실제 요청으로 일으키기 어려워 정문을 가짜로 바꿔 던지게 한다
// 웹 슬라이스는 @Component 를 띄우지 않는다. 컨트롤러가 쓰는 커서 코덱은 진짜를 넣는다(키는 Gradle 이 테스트마다 넣는다)
@WebMvcTest(AccountController.class)
@Import({CursorCodec.class, ErrorReporter.class})
class AccountControllerErrorTest {

    @Autowired
    MockMvcTester mockMvc;

    @MockitoBean
    AccountApi accountApi;

    @Test
    void 서버_버그로_난_IllegalArgumentException은_500_INTERNAL_ERROR와_traceId로_응답한다() {
        // 실제로 일어날 수 있는 버그: 계좌 시퀀스가 AccountNumber 의 자릿수를 넘음
        given(accountApi.open(any()))
                .willThrow(new IllegalArgumentException("account sequence out of range: 10000000000"));

        MvcTestResult result = mockMvc.post()
                .uri("/api/accounts")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"ownerName\": \"홍길동\"}")
                .exchange();

        assertThat(result)
                .hasStatus(HttpStatus.INTERNAL_SERVER_ERROR)
                .hasContentTypeCompatibleWith(MediaType.APPLICATION_JSON);
        assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("INTERNAL_ERROR");
        assertThat(result)
                .bodyJson()
                .extractingPath("$.data.traceId")
                .asString()
                .isNotBlank();
        assertThat(result).bodyText().doesNotContain("sequence").doesNotContain("10000000000");
        // 응답 헤더의 추적 ID 와 본문의 traceId 가 같은 값이다(레슨 10). 고객이 어느 쪽을 알려 줘도 같은 로그를 찾는다
        assertThat(result.getResponse().getHeader("X-Trace-Id")).isNotBlank();
        assertThat(result)
                .bodyJson()
                .extractingPath("$.data.traceId")
                .isEqualTo(result.getResponse().getHeader("X-Trace-Id"));
    }

    // 계좌번호 입력이 틀리면 계정계를 부르지 않는다(DB 조회 전에 막는다). 계좌번호를 받는 모든 경로를 본다
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "GET  | /api/accounts/{no}/transactions",
                "POST | /api/accounts/{no}/deposits",
                "POST | /api/accounts/{no}/withdrawals",
                "POST | /api/accounts/{no}/transfers",
                "POST | /api/accounts/{no}/suspend",
                "POST | /api/accounts/{no}/reactivate",
                "POST | /api/accounts/{no}/close",
                "POST | /api/accounts/{no}/transactions/3f1c2f4e-0000-4000-8000-000000000000/cancel"
            })
    void 경로의_계좌번호가_틀리면_400_INVALID_ACCOUNT_NUMBER이고_계정계를_부르지_않는다(String method, String uri) {
        MvcTestResult result = mockMvc.method(HttpMethod.valueOf(method))
                .uri(uri, "100--0000000001")
                .header("Idempotency-Key", "key-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\": 1000, \"toAccountNumber\": \"100-0000000002\"}")
                .exchange();

        assertThat(result).hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("INVALID_ACCOUNT_NUMBER");
        verifyNoInteractions(accountApi);
    }

    // 받는 계좌번호도 경로와 같은 정책이다(누락만 형식 오류)
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "{\"amount\": 1000}                                | INVALID_REQUEST",
                "{\"amount\": 1000, \"toAccountNumber\": null}     | INVALID_REQUEST",
                "{\"amount\": 1000, \"toAccountNumber\": \"\"}     | INVALID_ACCOUNT_NUMBER",
                "{\"amount\": 1000, \"toAccountNumber\": \" \"}    | INVALID_ACCOUNT_NUMBER",
                "{\"amount\": 1000, \"toAccountNumber\": \"abc\"}  | INVALID_ACCOUNT_NUMBER"
            })
    void 받는_계좌번호가_없거나_틀리면_400이고_계정계를_부르지_않는다(String body, String code) {
        MvcTestResult result = mockMvc.post()
                .uri("/api/accounts/{no}/transfers", "100-0000000001")
                .header("Idempotency-Key", "key-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .exchange();

        assertThat(result).hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(result).bodyJson().extractingPath("$.code").isEqualTo(code);
        verifyNoInteractions(accountApi);
    }
}
