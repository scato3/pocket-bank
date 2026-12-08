package com.pocketbank.external;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

// readTimeout 은 계좌 잠금 시간과 상관없다(호출은 트랜잭션 밖). 고객이 응답을 기다리는 상한이다
@ConfigurationProperties(prefix = "pocketbank.external-bank")
record ExternalBankProperties(String baseUrl, Duration connectTimeout, Duration readTimeout) {}
