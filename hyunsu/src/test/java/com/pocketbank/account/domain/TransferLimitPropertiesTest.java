package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class TransferLimitPropertiesTest {

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"0", "-1", "5000000.5"})
    void 한도가_없거나_0_이하거나_원_미만_단위가_있으면_거부한다(BigDecimal dailyLimit) {
        assertThatThrownBy(() -> new TransferLimitProperties(dailyLimit))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("pocketbank.transfer.daily-limit");
    }

    @Test
    void 소수부가_0인_표현은_받는다() {
        assertThat(new TransferLimitProperties(new BigDecimal("5000000.00")).dailyLimit())
                .isEqualByComparingTo("5000000");
    }
}
