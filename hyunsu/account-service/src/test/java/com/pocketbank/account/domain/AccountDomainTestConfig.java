package com.pocketbank.account.domain;

import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.AccountApi;
import com.pocketbank.shared.ErrorReporter;
import java.time.Clock;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

// 계정계 @DataJpaTest 공용 구성. 구성이 같은 클래스끼리만 컨텍스트를 재사용해서 Clock 설정을 클래스마다 따로 두지 않는다
// LedgerReconciliation 이 package-private 이라 이 패키지에 두고, 다른 패키지(AccountApiTest)에서 쓰도록 public 으로 둔다
@TestConfiguration(proxyBeanMethods = false)
@Import({
    TestcontainersConfiguration.class,
    AccountApi.class,
    AccountService.class,
    HoldService.class,
    DailyTransferLimit.class,
    IdempotencyStore.class,
    TransactionHistoryQuery.class,
    LedgerReconciliation.class,
    TrialBalance.class,
    BusinessCalendar.class,
    DailyClosing.class,
    BatchReadTransaction.class,
    CustomerAccounts.class,
    AccountLocks.class,
    AccountLockConfig.class,
    AccountAlerts.class,
    ErrorReporter.class
})
public class AccountDomainTestConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
