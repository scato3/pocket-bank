package com.pocketbank.account.domain;

import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.redisson.api.RFuture;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

// 계좌 단위 Redis 락. 트랜잭션을 열기 전에 잡아, 같은 계좌를 기다리는 요청이 DB 커넥션을 쥔 채 줄 서지 않게 한다
// 돈의 정합성은 DB 행 락이 지킨다. Redis 가 없으면 이 락만 건너뛰고 거래한다
@Component
public class AccountLocks {

    private static final Logger log = LoggerFactory.getLogger(AccountLocks.class);
    private static final String KEY_PREFIX = "pocketbank:account-lock:";

    private final RedissonClient redisson;
    private final AccountAlerts alerts;
    private final Duration waitTime;
    private final Duration leaseTime;
    private final AtomicBoolean unavailable = new AtomicBoolean();

    AccountLocks(RedissonClient redisson, AccountAlerts alerts, AccountLockProperties properties) {
        this.redisson = redisson;
        this.alerts = alerts;
        this.waitTime = properties.waitTime();
        this.leaseTime = properties.leaseTime();
    }

    // 함정: 트랜잭션 안에서 부르면 커넥션을 쥔 채 기다려 소용이 없다. @Transactional 서비스를 부르는 바깥에서 쓴다
    // 함정: 락 주인은 요청마다 새로 정한다. 스레드로 정하면 못 푼 락을 같은 요청 스레드가 재진입으로 다시 잡아 계속 늘린다
    public <T> T withAccounts(Supplier<T> work, String... accountNumbers) {
        long owner = ThreadLocalRandom.current().nextLong();
        List<RLock> held = new ArrayList<>();
        boolean acquired;
        try {
            acquired = lockInOrder(accountNumbers, owner, held);
        } catch (RedisException e) {
            unlockAll(held, owner);
            markUnavailable(e);
            return work.get();
        } catch (InterruptedException e) {
            unlockAll(held, owner);
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.SERVICE_BUSY);
        }
        if (!acquired) {
            unlockAll(held, owner);
            throw new BusinessException(ErrorCode.CONCURRENT_TRANSACTION);
        }
        markAvailable();
        try {
            return work.get();
        } finally {
            unlockAll(held, owner);
        }
    }

    // 계좌번호 순서로 하나씩 잡는다. 모두 같은 순서로 잡아 서로 기다리는 고리가 생기지 않는다
    // 함정: Redisson MultiLock 은 Redis 오류를 "못 잡음"으로 바꿔, Redis 장애 때 모든 거래를 거절한다
    // 함정: 유지 시간을 비우면 자동 연장(watchdog)이 돌아, 인스턴스가 락을 쥔 채 죽으면 오래 남는다
    private boolean lockInOrder(String[] accountNumbers, long owner, List<RLock> held) throws InterruptedException {
        long deadline = System.nanoTime() + waitTime.toNanos();
        for (String number : Arrays.stream(accountNumbers).sorted().toList()) {
            RLock lock = redisson.getLock(key(number));
            long remainingMillis = Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
            if (!await(lock.tryLockAsync(remainingMillis, leaseTime.toMillis(), TimeUnit.MILLISECONDS, owner))) {
                return false;
            }
            held.add(lock);
        }
        return true;
    }

    // 함정: 거래는 이미 커밋됐을 수 있다. 여기서 던지면 반영된 거래를 실패로 응답한다. 못 푼 락은 유지 시간이 지나면 풀린다
    // 키가 이미 없으면(유지 시간 초과, Redis 재시작) IllegalMonitorStateException 이 난다
    private static void unlockAll(List<RLock> held, long owner) {
        for (RLock lock : held.reversed()) {
            try {
                await(lock.unlockAsync(owner));
            } catch (RedisException | IllegalMonitorStateException e) {
                log.warn(
                        "account lock release failed, it expires by itself cause={}",
                        e.getClass().getSimpleName());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("account lock release interrupted, it expires by itself");
            }
        }
    }

    // 함정: 실패는 ExecutionException 이 여러 겹 감싸서 온다. 벗겨야 Redis 장애(RedisException)로 알아본다
    private static <V> V await(RFuture<V> future) throws InterruptedException {
        try {
            return future.get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            while ((cause instanceof ExecutionException || cause instanceof CompletionException)
                    && cause.getCause() != null) {
                cause = cause.getCause();
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException(cause);
        }
    }

    // 함정: Redisson 은 명령이 늦으면 키를 넣어 ERROR 로그를 남긴다. 키에 계좌번호를 그대로 두지 않는다
    static String key(String accountNumber) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(accountNumber.getBytes(StandardCharsets.UTF_8));
            return KEY_PREFIX + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // 장애가 이어지는 동안 거래마다 알리지 않고 끊긴 순간에 한 번만 알린다
    private void markUnavailable(RedisException e) {
        if (unavailable.compareAndSet(false, true)) {
            String cause = e.getClass().getSimpleName();
            log.warn("account lock unavailable, continuing with database locks only cause={}", cause);
            alerts.reportAccountLockUnavailable(cause);
        }
    }

    private void markAvailable() {
        if (unavailable.compareAndSet(true, false)) {
            log.info("account lock available again");
        }
    }
}
