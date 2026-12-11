package com.pocketbank.account.domain;

import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.shared.ErrorCode;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.redisson.api.RFuture;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisConnectionException;
import org.redisson.misc.CompletableFutureWrapper;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class AccountLocksTest {

    private static final String ACCOUNT = "100-0000009001";
    private static final String OTHER = "100-0000009002";
    private static final Duration LEASE_TIME = Duration.ofSeconds(15);

    final AccountAlerts alerts = mock(AccountAlerts.class);
    final AtomicInteger runs = new AtomicInteger();
    RedissonClient redisson;

    @AfterEach
    void 닫기() {
        if (redisson != null) {
            redisson.shutdown();
        }
    }

    @Test
    void Redis에_접속하지_못해도_클라이언트를_만들고_거래는_DB_락만으로_진행하며_알림은_한_번이다(CapturedOutput output) {
        // 닫힌 포트: 접속이 바로 거절된다
        AccountLocks locks = locks("redis://127.0.0.1:1", Duration.ofSeconds(3));

        long started = System.nanoTime();
        assertThat(locks.withAccounts(this::work, ACCOUNT)).isEqualTo("done");
        assertThat(locks.withAccounts(this::work, ACCOUNT)).isEqualTo("done");

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
        assertThat(runs.get()).isEqualTo(2);
        verify(alerts, times(1)).reportAccountLockUnavailable(anyString());
        assertThat(output.getAll()).contains("account lock unavailable").doesNotContain(ACCOUNT);
    }

    @Test
    void Redis가_돌아오면_다음_장애에_다시_알린다() throws Exception {
        RLock lock = mock(RLock.class);
        when(lock.tryLockAsync(anyLong(), anyLong(), eq(TimeUnit.MILLISECONDS), anyLong()))
                .thenReturn(failed(new RedisConnectionException("down")))
                .thenReturn(done(true))
                .thenReturn(failed(new RedisConnectionException("down again")));
        when(lock.unlockAsync(anyLong())).thenReturn(done(null));
        RedissonClient client = mock(RedissonClient.class);
        when(client.getLock(anyString())).thenReturn(lock);
        AccountLocks locks = new AccountLocks(client, alerts, properties("unused", Duration.ofSeconds(1)));

        for (int i = 0; i < 3; i++) {
            locks.withAccounts(this::work, ACCOUNT);
        }

        assertThat(runs.get()).isEqualTo(3);
        verify(alerts, times(2)).reportAccountLockUnavailable("RedisConnectionException");
        verify(lock, times(1)).unlockAsync(anyLong());
    }

    @Test
    void 락은_정한_유지_시간까지만_남는다() {
        AccountLocks locks = locks(TestcontainersConfiguration.redisAddress(), Duration.ofMillis(300));

        long ttl = locks.withAccounts(
                () -> redisson.getLock(AccountLocks.key(ACCOUNT)).remainTimeToLive(), ACCOUNT);

        // 자동 연장(watchdog)이면 30초에서 시작한다
        assertThat(ttl).isPositive().isLessThanOrEqualTo(LEASE_TIME.toMillis());
    }

    @Test
    void 거래_뒤_락을_못_풀어도_거래_결과를_돌려준다() throws Exception {
        RLock lock = mock(RLock.class);
        when(lock.tryLockAsync(anyLong(), anyLong(), eq(TimeUnit.MILLISECONDS), anyLong()))
                .thenReturn(done(true));
        when(lock.unlockAsync(anyLong()))
                .thenReturn(failed(new IllegalMonitorStateException("lost")))
                .thenReturn(failed(new RedisConnectionException("down")));
        RedissonClient client = mock(RedissonClient.class);
        when(client.getLock(anyString())).thenReturn(lock);
        AccountLocks locks = new AccountLocks(client, alerts, properties("unused", Duration.ofSeconds(1)));

        assertThat(locks.withAccounts(this::work, ACCOUNT)).isEqualTo("done");
        assertThat(locks.withAccounts(this::work, ACCOUNT)).isEqualTo("done");
    }

    @Test
    void 여러_계좌는_넘긴_순서와_상관없이_계좌번호_순서로_잡는다() throws Exception {
        RLock lock = mock(RLock.class);
        when(lock.tryLockAsync(anyLong(), anyLong(), eq(TimeUnit.MILLISECONDS), anyLong()))
                .thenReturn(done(true));
        when(lock.unlockAsync(anyLong())).thenReturn(done(null));
        RedissonClient client = mock(RedissonClient.class);
        when(client.getLock(anyString())).thenReturn(lock);
        AccountLocks locks = new AccountLocks(client, alerts, properties("unused", Duration.ofSeconds(1)));

        locks.withAccounts(this::work, OTHER, ACCOUNT);

        InOrder order = inOrder(client);
        order.verify(client).getLock(AccountLocks.key(ACCOUNT));
        order.verify(client).getLock(AccountLocks.key(OTHER));
        verify(lock, times(2)).unlockAsync(anyLong());
    }

    @Test
    void 같은_스레드라도_요청마다_다른_주인으로_잡고_그_주인으로_푼다() throws Exception {
        // 스레드가 주인이면 못 푼 락을 같은 요청 스레드가 재진입으로 다시 잡는다
        RLock lock = mock(RLock.class);
        when(lock.tryLockAsync(anyLong(), anyLong(), eq(TimeUnit.MILLISECONDS), anyLong()))
                .thenReturn(done(true));
        when(lock.unlockAsync(anyLong())).thenReturn(done(null));
        RedissonClient client = mock(RedissonClient.class);
        when(client.getLock(anyString())).thenReturn(lock);
        AccountLocks locks = new AccountLocks(client, alerts, properties("unused", Duration.ofSeconds(1)));

        locks.withAccounts(this::work, ACCOUNT);
        locks.withAccounts(this::work, ACCOUNT);

        ArgumentCaptor<Long> locked = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Long> unlocked = ArgumentCaptor.forClass(Long.class);
        verify(lock, times(2)).tryLockAsync(anyLong(), anyLong(), eq(TimeUnit.MILLISECONDS), locked.capture());
        verify(lock, times(2)).unlockAsync(unlocked.capture());
        assertThat(locked.getAllValues()).doesNotHaveDuplicates().isEqualTo(unlocked.getAllValues());
    }

    @Test
    void 락_키에_계좌번호를_그대로_두지_않는다() {
        assertThat(AccountLocks.key(ACCOUNT))
                .doesNotContain(ACCOUNT)
                .doesNotContain(ACCOUNT.replace("-", ""))
                .isEqualTo(AccountLocks.key(ACCOUNT))
                .isNotEqualTo(AccountLocks.key(OTHER));
    }

    @Test
    void 같은_계좌의_앞_거래가_상한보다_오래_쥐면_409로_거절하고_거래하지_않는다() throws Exception {
        AccountLocks locks = locks(TestcontainersConfiguration.redisAddress(), Duration.ofMillis(300));
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<String> first = CompletableFuture.supplyAsync(() -> locks.withAccounts(
                () -> {
                    held.countDown();
                    await(release);
                    return "first";
                },
                ACCOUNT));
        assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();

        assertRejected(() -> locks.withAccounts(this::work, ACCOUNT), ErrorCode.CONCURRENT_TRANSACTION);
        assertThat(runs.get()).isZero();
        // 다른 계좌는 기다리지 않는다
        assertThat(locks.withAccounts(this::work, OTHER)).isEqualTo("done");

        release.countDown();
        assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("first");
        assertThat(locks.withAccounts(this::work, ACCOUNT)).isEqualTo("done");
    }

    @Test
    void 두_계좌는_한꺼번에_잡아_하나라도_못_잡으면_잡은_쪽도_놓는다() throws Exception {
        AccountLocks locks = locks(TestcontainersConfiguration.redisAddress(), Duration.ofMillis(300));
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<String> holder = CompletableFuture.supplyAsync(() -> locks.withAccounts(
                () -> {
                    held.countDown();
                    await(release);
                    return "holder";
                },
                OTHER));
        assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();

        assertRejected(() -> locks.withAccounts(this::work, ACCOUNT, OTHER), ErrorCode.CONCURRENT_TRANSACTION);

        assertThat(redisson.getLock(AccountLocks.key(ACCOUNT)).isLocked()).isFalse();
        release.countDown();
        holder.get(5, TimeUnit.SECONDS);
        // 같은 계좌를 두 번 넘기면(같은 계좌 이체) 재진입으로 두 번 잡고 두 번 푼다
        assertThat(locks.withAccounts(this::work, ACCOUNT, ACCOUNT)).isEqualTo("done");
        assertThat(redisson.getLock(AccountLocks.key(ACCOUNT)).isLocked()).isFalse();
    }

    private AccountLocks locks(String address, Duration waitTime) {
        AccountLockProperties properties = properties(address, waitTime);
        redisson = new AccountLockConfig().accountLockRedisson(properties);
        return new AccountLocks(redisson, alerts, properties);
    }

    private static AccountLockProperties properties(String address, Duration waitTime) {
        return new AccountLockProperties(address, waitTime, LEASE_TIME, Duration.ofMillis(500));
    }

    private static <V> RFuture<V> done(V value) {
        return new CompletableFutureWrapper<>(value);
    }

    private static <V> RFuture<V> failed(Throwable error) {
        return new CompletableFutureWrapper<>(error);
    }

    private String work() {
        runs.incrementAndGet();
        return "done";
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
