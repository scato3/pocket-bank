package com.pocketbank.shared;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// 현재 시각을 알려 주는 Clock 을 스프링 빈으로 등록한다
// 서비스는 Instant.now() 를 직접 부르지 않고 이 Clock 을 주입받아 Instant.now(clock) 으로 시각을 얻는다
// 안 하면: 시각이 실행할 때마다 달라져서 "개설 시각", "5분 지난 거래 닫기" 같은 로직을 테스트로 고정해 검증할 수 없다
@Configuration(proxyBeanMethods = false) // 빈 설정 클래스. proxyBeanMethods = false: 메서드끼리 서로 부르지 않으니 프록시가 필요 없다
class ClockConfig {

    @Bean // 반환값을 스프링이 관리하는 객체(빈)로 등록한다. Clock 이 필요한 곳에 이 객체가 주입된다
    Clock clock() {
        return Clock.systemUTC(); // 실제 현재 시각, UTC 기준. 테스트에서는 고정 시각 Clock 으로 바꿔 끼운다
    }
}
