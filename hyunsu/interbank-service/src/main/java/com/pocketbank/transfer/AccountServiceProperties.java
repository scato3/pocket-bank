package com.pocketbank.transfer;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

// 계정계 내부 API. readTimeout 을 넘기면 결과 모름이다(보류가 됐을 수 있다)
@ConfigurationProperties(prefix = "pocketbank.account-service")
record AccountServiceProperties(String baseUrl, Duration connectTimeout, Duration readTimeout) {}
