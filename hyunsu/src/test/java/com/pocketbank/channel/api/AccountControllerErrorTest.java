package com.pocketbank.channel.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

import com.pocketbank.account.AccountApi;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

// 서버 버그는 실제 요청으로 일으키기 어려워 정문을 가짜로 바꿔 던지게 한다
// 웹 슬라이스는 @Component 를 띄우지 않는다. 컨트롤러가 쓰는 커서 코덱은 진짜를 넣는다(키는 Gradle 이 테스트마다 넣는다)
@WebMvcTest(AccountController.class)
@Import(CursorCodec.class)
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
    }
}
