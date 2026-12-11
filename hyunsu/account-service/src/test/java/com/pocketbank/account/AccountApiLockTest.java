package com.pocketbank.account;

import static com.pocketbank.TestIdempotencyKeys.newKey;
import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.account.domain.AccountDomainTestConfig;
import com.pocketbank.account.domain.AccountLockKeys;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

// 돈이 움직이는 정문 메서드가 모두 계좌 락을 거치는지 본다. 락을 먼저 잡으므로 없는 계좌·거래여도 락에서 거절된다
@DataJpaTest(properties = "pocketbank.account-lock.wait-time=200ms")
@Import(AccountDomainTestConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AccountApiLockTest {

    private static final String HELD = "100-0000009101";
    private static final String FREE = "100-0000009102";

    @Autowired
    AccountApi accountApi;

    @Autowired
    RedissonClient redisson;

    @Test
    void 다른_요청이_쥔_계좌로는_입금_출금_이체_취소_보류를_하지_않는다() throws Exception {
        ExecutorService holder = Executors.newSingleThreadExecutor();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            // Redisson 락은 잡은 스레드만 풀 수 있어 한 스레드에서 잡고 푼다
            Future<?> holding = holder.submit(() -> {
                RLock lock = redisson.getLock(AccountLockKeys.of(HELD));
                lock.lock();
                held.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } finally {
                    lock.unlock();
                }
                return null;
            });
            assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
            BigDecimal amount = new BigDecimal("1000");

            assertRejected(() -> accountApi.deposit(newKey(), HELD, amount), ErrorCode.CONCURRENT_TRANSACTION);
            assertRejected(() -> accountApi.withdraw(newKey(), HELD, amount), ErrorCode.CONCURRENT_TRANSACTION);
            assertRejected(() -> accountApi.transfer(newKey(), FREE, HELD, amount), ErrorCode.CONCURRENT_TRANSACTION);
            assertRejected(
                    () -> accountApi.cancel(newKey(), HELD, UUID.randomUUID()), ErrorCode.CONCURRENT_TRANSACTION);
            assertRejected(
                    () -> accountApi.placeHold(UUID.randomUUID(), HELD, amount), ErrorCode.CONCURRENT_TRANSACTION);
            // 쥔 계좌가 아니면 락을 지나 DB 까지 간다
            assertRejected(() -> accountApi.deposit(newKey(), FREE, amount), ErrorCode.ACCOUNT_NOT_FOUND);

            release.countDown();
            holding.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            holder.shutdown();
        }
    }
}
