package com.pocketbank.account.domain;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

// 거래 이벤트(알림) 발행과 누락 대사 설정
@ConfigurationProperties(prefix = "pocketbank.transaction-events")
record TransactionEventProperties(String topic, Reconciliation reconciliation, Endpoint notificationService) {

    // lag: 이만큼 지난 전표만 확인한다. maxWindow: 한 번에 확인하는 구간의 최대 길이
    record Reconciliation(Duration lag, Duration maxWindow) {}

    record Endpoint(String baseUrl, Duration connectTimeout, Duration readTimeout) {}
}
