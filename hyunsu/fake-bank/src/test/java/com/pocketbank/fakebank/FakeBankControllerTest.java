package com.pocketbank.fakebank;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

// 은행 앱(ExternalBankApi)이 기대하는 상대 은행 규격을 지키는지 본다
class FakeBankControllerTest {

    private static final Instant NOW = Instant.parse("2026-12-08T01:00:00Z");

    private final MockMvcTester bank = MockMvcTester.of(new FakeBankController(
            new FakeBankProperties(Duration.ZERO, "9999", Duration.ofMinutes(10)), Clock.fixed(NOW, ZoneOffset.UTC)));

    @Test
    void 송금하면_완료하고_조회에도_완료로_답한다() {
        assertThat(send("r-1", "100-0000000001", NOW)).bodyJson().extractingPath("$.status").isEqualTo("COMPLETED");
        assertThat(bank.get().uri("/transfers/r-1")).hasStatusOk().bodyJson().extractingPath("$.status")
                .isEqualTo("COMPLETED");
    }

    @Test
    void 같은_요청_번호는_한_번만_처리하고_처음_결과를_돌려준다() {
        send("r-2", "100-0000000001", NOW);

        // 두 번째는 거절될 계좌로 보내도 처음 결과(완료)를 돌려준다
        assertThat(send("r-2", "100-0000009999", NOW)).bodyJson().extractingPath("$.status").isEqualTo("COMPLETED");
    }

    @Test
    void 거절_계좌와_처리_마감이_지난_요청은_REJECTED() {
        assertThat(send("r-3", "100-0000009999", NOW)).bodyJson().extractingPath("$.status").isEqualTo("REJECTED");
        assertThat(send("r-4", "100-0000000001", NOW.minus(Duration.ofMinutes(11))))
                .bodyJson()
                .extractingPath("$.status")
                .isEqualTo("REJECTED");
    }

    @Test
    void 받은_적_없는_요청_번호는_404와_NOT_FOUND_본문() {
        assertThat(bank.get().uri("/transfers/none"))
                .hasStatus(404)
                .bodyJson()
                .extractingPath("$.status")
                .isEqualTo("NOT_FOUND");
    }

    private org.springframework.test.web.servlet.assertj.MvcTestResult send(
            String requestId, String accountNumber, Instant requestedAt) {
        return bank.post()
                .uri("/transfers")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"requestId\":\"" + requestId + "\",\"bankCode\":\"088\",\"accountNumber\":\"" + accountNumber
                        + "\",\"amount\":700,\"requestedAt\":\"" + requestedAt + "\"}")
                .exchange();
    }
}
