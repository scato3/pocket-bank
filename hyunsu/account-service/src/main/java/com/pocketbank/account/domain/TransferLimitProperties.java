package com.pocketbank.account.domain;

import java.math.BigDecimal;
import org.springframework.boot.context.properties.ConfigurationProperties;

// 설정이 빠지거나 0 이하거나 원 미만 단위가 있으면 첫 이체가 아니라 앱 시작 때 실패한다(금액은 원 단위 정수다)
@ConfigurationProperties(prefix = "pocketbank.transfer")
record TransferLimitProperties(BigDecimal dailyLimit) {

    TransferLimitProperties {
        if (dailyLimit == null
                || dailyLimit.signum() <= 0
                || dailyLimit.stripTrailingZeros().scale() > 0) {
            throw new IllegalArgumentException("pocketbank.transfer.daily-limit must be a positive whole won amount");
        }
    }
}
