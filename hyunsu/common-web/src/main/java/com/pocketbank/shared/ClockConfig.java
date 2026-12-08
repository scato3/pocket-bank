package com.pocketbank.shared;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// 모든 코드는 Instant.now() 대신 이 Clock 을 주입받아 쓴다. 테스트는 Clock.fixed 로 바꿔 끼운다
@Configuration(proxyBeanMethods = false)
class ClockConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
