package com.pocketbank.notification;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

// 거래 이벤트 토픽과 처리 실패를 다시 시도하는 설정
@Validated
@ConfigurationProperties(prefix = "pocketbank.transaction-events")
record TransactionEventProperties(
        @NotBlank String topic, @Valid @NotNull Retry retry) {

    // 간격은 두 배씩 늘려 maxInterval 까지. alertFromAttempt 번째 전달부터 오래 걸린다고 알린다
    record Retry(
            @NotNull Duration initialInterval,
            @NotNull Duration maxInterval,
            @Min(2) int alertFromAttempt) {}
}
