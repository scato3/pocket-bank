package com.pocketbank.transfer;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class InterbankRecoveryPropertiesTest {

    @Test
    void 요청_없음_확정이_상대_은행_처리_마감보다_빠르면_앱이_뜨지_않는다() {
        assertThatThrownBy(() -> new InterbankRecoveryProperties(
                        Duration.ofMinutes(1), Duration.ofMinutes(10), Duration.ofMinutes(30)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 수동_확인이_요청_없음_확정보다_빠르거나_값이_빠지면_앱이_뜨지_않는다() {
        assertThatThrownBy(() -> new InterbankRecoveryProperties(
                        Duration.ofMinutes(1), Duration.ofMinutes(11), Duration.ofMinutes(11)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new InterbankRecoveryProperties(null, Duration.ofMinutes(11), Duration.ofMinutes(30)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
