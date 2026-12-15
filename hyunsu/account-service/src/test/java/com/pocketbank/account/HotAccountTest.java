package com.pocketbank.account;

import static com.pocketbank.TestAccounts.balanceOf;
import static com.pocketbank.TestCustomers.CUSTOMER;
import static com.pocketbank.TestIdempotencyKeys.newKey;
import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.TestAccounts;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.domain.AccountDomainTestConfig;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

// 한 계좌에 요청이 몰려도 그 계좌 대기가 커넥션 풀을 다 쓰지 않는지 본다
// 락 대기 상한을 늘린다. 운영값(1초)이면 행 락을 쥐고 재는 동안 줄 선 요청이 409 로 끝난다
@DataJpaTest(properties = "pocketbank.account-lock.wait-time=30s")
@Import(AccountDomainTestConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(60)
class HotAccountTest {

    // Hikari 풀(10개)보다 많게 둔다
    private static final int HOT_REQUESTS = 12;

    @Autowired
    AccountApi accountApi;

    @Autowired
    JdbcClient jdbcClient;

    final JdbcClient owner = JdbcClient.create(TestcontainersConfiguration.ownerDataSource());
    final List<String> committedAccounts = new ArrayList<>();

    @AfterEach
    void 커밋된_계좌_지우기() {
        TestAccounts.deleteAll(committedAccounts);
    }

    @Test
    void 한_계좌에_요청이_몰려도_다른_계좌_입금은_커넥션을_기다리지_않는다() throws Exception {
        String hot = open();
        String other = open();
        ExecutorService executor = Executors.newFixedThreadPool(HOT_REQUESTS + 1);
        List<Future<TransactionResult>> hotDeposits = new ArrayList<>();
        CountDownLatch started = new CountDownLatch(HOT_REQUESTS);
        try (Connection lockHolder =
                TestcontainersConfiguration.ownerDataSource().getConnection()) {
            lockHolder.setAutoCommit(false);
            try (PreparedStatement lock =
                    lockHolder.prepareStatement("SELECT 1 FROM accounts WHERE account_number = ? FOR UPDATE")) {
                lock.setString(1, hot);
                lock.execute();
            }
            for (int i = 0; i < HOT_REQUESTS; i++) {
                hotDeposits.add(executor.submit(() -> {
                    started.countDown();
                    return accountApi.deposit(CUSTOMER, newKey(), hot, new BigDecimal("1000"));
                }));
            }
            started.await();
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> appSessionsWaitingForLock() >= 1);
            // 나머지 요청이 커넥션이나 Redis 락 대기에 들어갈 시간을 준다
            Thread.sleep(500);

            Future<TransactionResult> otherDeposit =
                    executor.submit(() -> accountApi.deposit(CUSTOMER, newKey(), other, new BigDecimal("1000")));

            // 몰린 계좌 대기가 커넥션을 쥐면 풀이 바닥나 여기서 커넥션 대기 상한(3초)까지 기다린다
            assertThat(otherDeposit.get(1, TimeUnit.SECONDS).account().balance())
                    .isEqualByComparingTo("1000");
            assertThat(appSessionsWaitingForLock()).isEqualTo(1);
            lockHolder.rollback();
        } finally {
            executor.shutdown();
        }
        for (Future<TransactionResult> deposit : hotDeposits) {
            deposit.get(10, TimeUnit.SECONDS);
        }
        assertThat(balanceOf(jdbcClient, hot)).isEqualTo(String.valueOf(1000 * HOT_REQUESTS));
    }

    private int appSessionsWaitingForLock() {
        return owner.sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND usename = :user")
                .param("user", TestcontainersConfiguration.APP_USER)
                .query(Integer.class)
                .single();
    }

    private String open() {
        String accountNumber = accountApi.open(newKey(), CUSTOMER, "홍길동").accountNumber();
        committedAccounts.add(accountNumber);
        return accountNumber;
    }
}
