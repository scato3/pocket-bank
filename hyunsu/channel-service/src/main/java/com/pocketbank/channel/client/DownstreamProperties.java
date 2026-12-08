package com.pocketbank.channel.client;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

// 채널계가 부르는 내부 서비스 주소와 시간 상한. readTimeout 을 넘기면 결과 모름이라 고객에게 503(같은 멱등키로 다시)으로 답한다
@ConfigurationProperties(prefix = "pocketbank")
record DownstreamProperties(Endpoint accountService, Endpoint interbankService) {

    record Endpoint(String baseUrl, Duration connectTimeout, Duration readTimeout) {}
}
