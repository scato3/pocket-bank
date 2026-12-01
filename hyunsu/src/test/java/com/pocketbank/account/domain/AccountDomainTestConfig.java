package com.pocketbank.account.domain;

import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.AccountApi;
import java.time.Clock;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

// 계정계 @DataJpaTest 공용 구성. Spring 은 구성(@Import 한 설정 클래스, 빈 교체 등)이 같은 테스트 클래스끼리만 컨텍스트를
// 재사용한다. 클래스마다 내용이 같은 Clock 설정을 따로 두면 설정 클래스가 달라 컨텍스트가 클래스마다 새로 뜬다
// 저장소 테스트도 이 구성을 써서 서비스 빈이 같이 뜬다. 서비스 배선이 깨지면 저장소 테스트도 함께 실패한다(컨텍스트를 아끼는 대가)
// 고정 시각이나 스파이 빈이 필요한 테스트(AccountServiceTest)는 이 구성을 쓰지 않고 따로 뜬다
// LedgerReconciliation 이 package-private 이라 이 패키지에 두고, 다른 패키지(AccountApiTest)에서 쓰도록 public 으로 둔다
@TestConfiguration(proxyBeanMethods = false)
@Import({
    TestcontainersConfiguration.class,
    AccountApi.class,
    AccountService.class,
    DailyTransferLimit.class,
    IdempotencyStore.class,
    TransactionHistoryQuery.class,
    LedgerReconciliation.class
})
public class AccountDomainTestConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
