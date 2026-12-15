package com.pocketbank.transfer.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;

import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import com.pocketbank.shared.ErrorReporter;
import com.pocketbank.transfer.InterbankTransferFlow;
import com.pocketbank.transfer.InterbankTransferResult;
import com.pocketbank.transfer.InterbankTransferStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

// 대외계 내부 API: 끝난 상태(FAILED 포함)도 200 으로 돌려주고, 업무 오류는 우리 규격의 4xx 로 준다
@WebMvcTest(InterbankTransferController.class)
@Import(ErrorReporter.class)
class InterbankTransferControllerTest {

    static final String ACCOUNT = "100-0000000001";

    @Autowired
    MockMvcTester mockMvc;

    @MockitoBean
    InterbankTransferFlow flow;

    @Test
    void 실패로_끝난_송금도_200과_상태로_돌려준다() {
        UUID id = UUID.randomUUID();
        given(flow.transfer(any(), any(), any(), any(), any(), any()))
                .willReturn(new InterbankTransferResult(
                        id, InterbankTransferStatus.FAILED, new BigDecimal("700"), Instant.now()));

        MvcTestResult result = transfer("{\"toBankCode\":\"088\",\"toAccountNumber\":\"100-2\",\"amount\":700}");

        assertThat(result).hasStatus(HttpStatus.OK);
        assertThat(result).bodyJson().extractingPath("$.data.status").isEqualTo("FAILED");
        assertThat(result).bodyJson().extractingPath("$.data.transactionId").isEqualTo(id.toString());
    }

    @Test
    void 보류_거절은_그_업무_오류로_답한다() {
        given(flow.transfer(any(), any(), any(), any(), any(), any()))
                .willThrow(new BusinessException(ErrorCode.INSUFFICIENT_BALANCE));

        MvcTestResult result = transfer("{\"toBankCode\":\"088\",\"toAccountNumber\":\"100-2\",\"amount\":700}");

        assertThat(result).hasStatus(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("INSUFFICIENT_BALANCE");
    }

    @Test
    void 은행_코드가_숫자_세_자리가_아니면_400이고_흐름을_부르지_않는다() {
        MvcTestResult result = transfer("{\"toBankCode\":\"88\",\"toAccountNumber\":\"100-2\",\"amount\":700}");

        assertThat(result).hasStatus(HttpStatus.BAD_REQUEST);
        verifyNoInteractions(flow);
    }

    private MvcTestResult transfer(String body) {
        return mockMvc.post()
                .uri("/internal/accounts/{no}/interbank-transfers", ACCOUNT)
                .header("Idempotency-Key", "key-1")
                .header("X-Customer-Id", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .exchange();
    }
}
