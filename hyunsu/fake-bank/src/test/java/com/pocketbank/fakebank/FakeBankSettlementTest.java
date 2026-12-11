package com.pocketbank.fakebank;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

// 은행 앱의 정산 대사 작업이 기대하는 정산 파일 규격을 지키는지 본다
class FakeBankSettlementTest {

    // 2026-12-07 한국 날짜는 2026-12-06T15:00Z 부터 2026-12-07T15:00Z 전까지다
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-07T14:58:00Z"));
    private final MockMvcTester bank = MockMvcTester.of(
            new FakeBankController(new FakeBankProperties(Duration.ZERO, "9999", Duration.ofMinutes(10)), clock));

    @Test
    void 그날_완료한_송금만_요청_번호_순으로_싣고_끝에_건수와_합계를_붙인다() {
        // 처리 마감에 걸려 거절되지 않게 전날 송금은 전날 시각에 보낸다
        clock.set(Instant.parse("2026-12-06T14:58:00Z"));
        send("r-prev-day", "100-0000000004", "100", "2026-12-06T14:59:59Z");
        clock.set(Instant.parse("2026-12-07T14:58:00Z"));
        send("r-b", "100-0000000001", "300", "2026-12-07T14:59:59Z");
        send("r-a", "100-0000000002", "700", "2026-12-07T14:55:00Z");
        send("r-rejected", "100-0000009999", "500", "2026-12-07T14:56:00Z");
        send("r-next-day", "100-0000000003", "900", "2026-12-07T15:00:00Z");
        clock.set(Instant.parse("2026-12-07T15:10:00Z"));

        assertThat(bank.get().uri("/settlements/2026-12-07"))
                .hasStatusOk()
                .hasContentTypeCompatibleWith(new MediaType("text", "csv"))
                .hasBodyTextEqualTo("H,2026-12-07\nD,r-a,700\nD,r-b,300\nT,2,1000\n");
    }

    @Test
    void 완료한_송금이_없는_날도_머리와_꼬리는_준다() {
        clock.set(Instant.parse("2026-12-07T15:10:00Z"));

        assertThat(bank.get().uri("/settlements/2026-12-07")).hasStatusOk().hasBodyTextEqualTo("H,2026-12-07\nT,0,0\n");
    }

    @Test
    void 그날이_끝나고_처리_마감이_지나기_전에는_파일이_없다() {
        // 23:59 에 받은 요청은 다음 날 00:09 까지 처리될 수 있다
        assertThat(bank.get().uri("/settlements/2026-12-07")).hasStatus(404);
        clock.set(Instant.parse("2026-12-07T15:09:59Z"));
        assertThat(bank.get().uri("/settlements/2026-12-07")).hasStatus(404);
    }

    private void send(String requestId, String accountNumber, String amount, String requestedAt) {
        assertThat(bank.post()
                        .uri("/transfers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestId\":\"" + requestId + "\",\"bankCode\":\"088\",\"accountNumber\":\""
                                + accountNumber + "\",\"amount\":" + amount + ",\"requestedAt\":\"" + requestedAt
                                + "\"}"))
                .hasStatusOk();
    }

    private static final class MutableClock extends Clock {

        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void set(Instant now) {
            this.now = now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
