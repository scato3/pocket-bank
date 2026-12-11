# 레슨 21a · 한 계좌 몰림 — Redisson 계좌 락

- 상태: 푸시
- 범위: account-service 한 모듈(+ 로컬 실행용 `compose.yaml` Redis, ROADMAP)

## 문제 (재현)

가게 계좌처럼 한 계좌로 거래가 몰리면, 요청마다 트랜잭션을 열면서 DB 커넥션을 잡은 채 그 계좌 행 락(`lock_timeout=3s`)을 기다린다. 커넥션 풀(10개)이 몰린 계좌 대기로 차면 상관없는 계좌의 거래도 커넥션을 못 받는다(`connection-timeout: 3000`).

- `HotAccountTest`: 바깥 연결이 계좌 A 행 락을 쥔 동안 A 입금 12건 → 다른 계좌 B 입금이 1초 안에 끝나지 않음(`TimeoutException`). 실패 확인 → 고친 뒤 통과(B 1초 안, A는 DB 락 대기 1건, A 잔액 12,000)

## 결정 (사용자 선택)

- 락 위치: **커넥션 전 계좌 락**. 입금·출금·이체·취소(요청 계좌)·보류가 트랜잭션을 열기 전에 계좌별 Redis 락을 잡는다. 기다리는 요청은 커넥션을 쥐지 않는다. 돈의 정합성은 지금처럼 DB 행 락이 지킨다
- Redis 장애: **Redis 없이 진행(fail-open)**. 락만 건너뛰고 DB 락으로 거래하며, 끊긴 순간 Sentry WARNING 한 번

| 방법 | 푸는 것 | 못 푸는 것 | 이 프로젝트 |
|---|---|---|---|
| **Redisson 계좌 락(트랜잭션 전)** | 대기가 커넥션 밖에서 일어나 풀이 바닥나지 않는다. 여러 인스턴스에서도 같은 줄 | Redis 인프라가 늘고, Redis 장애 정책이 필요 | **선택** |
| 계좌별 동시 수 제한(세마포어) | 몰리면 바로 거절해 대기 자체가 없다 | 몰린 계좌의 정상 거래도 거절된다 | 보류 |
| JVM 안 `ReentrantLock` | 의존성 없음 | 인스턴스가 둘이면 소용없다 | 제외 |
| PostgreSQL advisory lock | Redis 없이 계좌 단위 락 | 이것도 커넥션을 쥔 채 기다린다 | 제외 |
| `NOWAIT`로 즉시 409 | 풀은 지킨다 | 몰린 계좌 거래가 대부분 실패 | 제외 |

라이브러리: `org.redisson:redisson` 4.8.0(2026-10). 스프링 스타터 대신 클라이언트만 써서 Spring Data Redis를 들이지 않았다. 빈은 `AccountLockConfig`에서 직접 만든다.

## 구현 중 확인한 Redisson 동작 (javap·테스트로 확인)

- **`RedissonMultiLock`은 쓰지 않는다**: `tryLock`이 각 락의 예외를 모두 잡아 "못 잡음"으로 바꾼다(예외 표 `java/lang/Exception` → false). Redis가 죽으면 대기 상한 동안 다시 시도하다 모든 거래를 409로 거절해 정한 정책(fail-open)과 반대가 된다. 테스트로 먼저 발견 → 계좌번호 순서로 하나씩 잡도록 바꿨다
- **자동 연장(watchdog)을 끈다**: 유지 시간을 비우면 `RenewalTask`가 10초마다 연장하고, 실패하면 `"Can't update locks {} expiration"`으로 키를 ERROR 로그에 찍는다. 인스턴스가 락을 쥔 채 죽으면 30초 남는다. → `lease-time: 15s`(트랜잭션 상한 10초 + 커넥션 대기 3초보다 길게)
- **락 주인을 요청마다 정한다**: `RLock` 주인은 기본이 스레드다. 해제가 실패해 키가 남으면 같은 Tomcat 스레드가 재진입으로 다시 잡고 유지 시간을 계속 늘려 그 계좌가 닫힌다. → `tryLockAsync(..., owner)`/`unlockAsync(owner)`에 요청별 난수를 넘긴다
- **키에 계좌번호를 두지 않는다**: Redisson은 대기 중 응답 초과 때 `"... params: [키]"`가 담긴 예외 메시지를 ERROR 로그로 남긴다. → 키는 `pocketbank:account-lock:` + 계좌번호 SHA-256
- **비동기 실패는 `ExecutionException`이 두 겹**이다(`ExecutionException` → `ExecutionException` → `RedisConnectionException`). 벗겨야 Redis 장애로 알아본다(테스트로 발견)
- **Redis 없이 시작**: `setLazyInitialization(true)`라 접속하지 않고 뜬다. 다시 시도는 0회, 응답·접속 상한 500ms라 장애 동안 거래마다 최대 약 0.5초 늦어진다

## 운영 코드·설정 (git diff 그대로, 테스트 코드 제외)

### `account-service/build.gradle.kts`

**왜:** Redisson 클라이언트만 넣는다. 스타터를 쓰면 Spring Data Redis 자동 설정까지 들어온다.

```diff
diff --git a/hyunsu/account-service/build.gradle.kts b/hyunsu/account-service/build.gradle.kts
index 44b70f6..7ed44db 100644
--- a/hyunsu/account-service/build.gradle.kts
+++ b/hyunsu/account-service/build.gradle.kts
@@ -12,6 +12,8 @@ dependencies {
     // 거래 이벤트(알림)를 Kafka 로 보낸다
     implementation("org.springframework.boot:spring-boot-starter-kafka")
     implementation("org.flywaydb:flyway-database-postgresql")
+    // 계좌 락(AccountLocks)
+    implementation("org.redisson:redisson:4.8.0")
     developmentOnly("org.springframework.boot:spring-boot-docker-compose")
     runtimeOnly("org.postgresql:postgresql")
     implementation("io.github.openfeign.querydsl:querydsl-jpa:$querydslVersion") {
```

### `account-service/src/main/java/com/pocketbank/account/AccountApi.java`

**왜:** 돈이 움직이는 정문 메서드를 트랜잭션 밖에서 계좌 락으로 감싼다. 서비스(@Transactional) 안에서 잡으면 커넥션을 쥔 채 기다려 소용이 없다. 취소는 상대 계좌를 원전표에서 읽어야 알 수 있어 요청 계좌만 잡는다.

```diff
diff --git a/hyunsu/account-service/src/main/java/com/pocketbank/account/AccountApi.java b/hyunsu/account-service/src/main/java/com/pocketbank/account/AccountApi.java
index a453b83..ca137a7 100644
--- a/hyunsu/account-service/src/main/java/com/pocketbank/account/AccountApi.java
+++ b/hyunsu/account-service/src/main/java/com/pocketbank/account/AccountApi.java
@@ -1,5 +1,6 @@
 package com.pocketbank.account;
 
+import com.pocketbank.account.domain.AccountLocks;
 import com.pocketbank.account.domain.AccountService;
 import com.pocketbank.account.domain.HoldService;
 import com.pocketbank.account.domain.TransactionHistoryQuery;
@@ -17,12 +18,17 @@ public class AccountApi {
     private final AccountService accountService;
     private final HoldService holdService;
     private final TransactionHistoryQuery transactionHistoryQuery;
+    private final AccountLocks accountLocks;
 
     AccountApi(
-            AccountService accountService, HoldService holdService, TransactionHistoryQuery transactionHistoryQuery) {
+            AccountService accountService,
+            HoldService holdService,
+            TransactionHistoryQuery transactionHistoryQuery,
+            AccountLocks accountLocks) {
         this.accountService = accountService;
         this.holdService = holdService;
         this.transactionHistoryQuery = transactionHistoryQuery;
+        this.accountLocks = accountLocks;
     }
 
     // 쓰기 요청(개설·돈이 움직이는 거래)은 멱등키가 있어야만 부를 수 있다. 같은 키로 다시 오면 첫 결과를 돌려준다
@@ -31,16 +37,19 @@ public class AccountApi {
     }
 
     public TransactionResult deposit(IdempotencyKey key, String accountNumber, BigDecimal amount) {
-        return accountService.deposit(key, accountNumber, amount);
+        return accountLocks.withAccounts(() -> accountService.deposit(key, accountNumber, amount), accountNumber);
     }
 
     public TransactionResult withdraw(IdempotencyKey key, String accountNumber, BigDecimal amount) {
-        return accountService.withdraw(key, accountNumber, amount);
+        return accountLocks.withAccounts(() -> accountService.withdraw(key, accountNumber, amount), accountNumber);
     }
 
     public TransactionResult transfer(
             IdempotencyKey key, String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
-        return accountService.transfer(key, fromAccountNumber, toAccountNumber, amount);
+        return accountLocks.withAccounts(
+                () -> accountService.transfer(key, fromAccountNumber, toAccountNumber, amount),
+                fromAccountNumber,
+                toAccountNumber);
     }
 
     public AccountResult suspend(String accountNumber) {
@@ -56,12 +65,14 @@ public class AccountApi {
     }
 
     public TransactionResult cancel(IdempotencyKey key, String accountNumber, UUID transactionNumber) {
-        return accountService.cancel(key, accountNumber, transactionNumber);
+        // 상대 계좌(이체 취소)는 원전표를 읽어야 알 수 있어 요청 계좌만 잡는다. 상대 계좌는 DB 락이 맡는다
+        return accountLocks.withAccounts(
+                () -> accountService.cancel(key, accountNumber, transactionNumber), accountNumber);
     }
 
     // 지급 보류(타행 송금 등). 보류 번호로 멱등하다
     public HoldResult placeHold(UUID holdId, String accountNumber, BigDecimal amount) {
-        return holdService.place(holdId, accountNumber, amount);
+        return accountLocks.withAccounts(() -> holdService.place(holdId, accountNumber, amount), accountNumber);
     }
 
     public HoldResult settleHold(UUID holdId) {
```

### `account-service/src/main/java/com/pocketbank/account/domain/AccountAlerts.java`

**왜:** Redis 락을 못 쓰게 된 순간 WARNING 한 번. 돈은 맞으니 ERROR가 아니다. 태그는 예외 종류만(메시지에 키가 들어간다).

```diff
diff --git a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountAlerts.java b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountAlerts.java
index 194f17b..d034b23 100644
--- a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountAlerts.java
+++ b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountAlerts.java
@@ -67,4 +67,10 @@ class AccountAlerts {
                 "transaction-events-republished",
                 Map.of("republishedCount", String.valueOf(count)));
     }
+
+    // 계좌 Redis 락(AccountLocks)을 못 써 DB 락만으로 거래하고 있다
+    void reportAccountLockUnavailable(String cause) {
+        errorReporter.reportAlert(
+                "account lock unavailable", SentryLevel.WARNING, "account-lock-unavailable", Map.of("cause", cause));
+    }
 }
```

### `account-service/src/main/resources/application.yml`

**왜:** 대기 상한 1초(채널계 읽기 상한 12초 안에 들도록), 유지 시간 15초(트랜잭션 상한 10초 + 커넥션 대기 3초보다 길게), Redis 상한 500ms.

```diff
diff --git a/hyunsu/account-service/src/main/resources/application.yml b/hyunsu/account-service/src/main/resources/application.yml
index 1c49493..d73835d 100644
--- a/hyunsu/account-service/src/main/resources/application.yml
+++ b/hyunsu/account-service/src/main/resources/application.yml
@@ -94,6 +94,15 @@ pocketbank:
     # 영업일 전환 주기(한국 시간). 자정 실행을 놓치거나 실패해도 10분 안에 따라잡는다
     # 이미 넘어갔으면 잠그지 않고 끝난다. 앱 시작 때도 한 번 돈다
     switch-cron: "0 */10 * * * *"
+  account-lock:
+    redis-address: ${POCKETBANK_ACCOUNT_LOCK_REDIS_ADDRESS:redis://localhost:6379}
+    # 같은 계좌 앞 거래를 기다리는 상한. 넘기면 409(CONCURRENT_TRANSACTION)
+    # 함정: 트랜잭션 상한(10초) 밖에서 더해진다. 채널계 읽기 상한(12초)을 넘지 않게 짧게 둔다
+    wait-time: 1s
+    # 락이 남는 최대 시간. 트랜잭션 상한(10초)보다 길게. 인스턴스가 락을 쥔 채 죽으면 이만큼 그 계좌가 409 를 받는다
+    lease-time: 15s
+    # Redis 응답·접속 상한. Redis 장애 동안 거래마다 이만큼 늦어진다
+    redis-timeout: 500ms
   transaction-events:
     topic: pocketbank.account.transaction-posted
     reconciliation:
```

### `compose.yaml`

**왜:** 로컬 Redis. 락만 두니 저장(RDB·AOF)을 끈다. compose 안의 계정계는 `redis:6379`로 붙는다.

```diff
diff --git a/hyunsu/compose.yaml b/hyunsu/compose.yaml
index 723b6eb..738516f 100644
--- a/hyunsu/compose.yaml
+++ b/hyunsu/compose.yaml
@@ -1,4 +1,4 @@
-# 로컬 PostgreSQL(서비스별 database)·Kafka·가짜 상대 은행. 서비스는 ./gradlew :<서비스>:bootRun 으로 띄운다
+# 로컬 PostgreSQL(서비스별 database)·Kafka·Redis·가짜 상대 은행. 서비스는 ./gradlew :<서비스>:bootRun 으로 띄운다
 # 서비스까지 컨테이너로 띄우려면: ./gradlew bootJar && docker compose --profile apps up
 services:
   postgres:
@@ -72,6 +72,15 @@ services:
     ports:
       - '127.0.0.1:9092:9092'
 
+  # 계정계 계좌 락. 데이터를 남기지 않는다(락만 둔다)
+  redis:
+    image: 'redis:8.6-alpine'
+    command: ['redis-server', '--save', '', '--appendonly', 'no']
+    labels:
+      org.springframework.boot.ignore: true
+    ports:
+      - '127.0.0.1:6379:6379'
+
   # 서비스(profile apps). 계정계·대외계 내부 API 는 포트를 밖에 열지 않는다(서비스 간 인증 전). 채널계만 연다
   account-service:
     profiles: ['apps']
@@ -85,6 +94,7 @@ services:
       POSTGRES_PASSWORD: ${POSTGRES_PASSWORD}
       POSTGRES_APP_PASSWORD: ${POSTGRES_APP_PASSWORD}
       KAFKA_BOOTSTRAP_SERVERS: kafka:19092
+      POCKETBANK_ACCOUNT_LOCK_REDIS_ADDRESS: redis://redis:6379
       POCKETBANK_NOTIFICATION_SERVICE_URL: http://notification-service:8083
       SENTRY_DSN: ${SENTRY_DSN:-}
       SENTRY_ENVIRONMENT: ${SENTRY_ENVIRONMENT:-local}
@@ -97,6 +107,8 @@ services:
         condition: service_healthy
       kafka:
         condition: service_started
+      redis:
+        condition: service_started
 
   interbank-service:
     profiles: ['apps']
```

### `ROADMAP.md`

**왜:** 진행 순서 7을 완료로 표시하고 레슨 21a를 적는다.

```diff
diff --git a/hyunsu/ROADMAP.md b/hyunsu/ROADMAP.md
index 05078fe..5f93210 100644
--- a/hyunsu/ROADMAP.md
+++ b/hyunsu/ROADMAP.md
@@ -19,7 +19,7 @@
 4. ShedLock으로 예약 작업 중복 실행 막기 ✅ (16d)
 5. Resilience4j와 서비스 간 장애 대응(17) ✅
 6. Transactional Outbox와 Kafka 이벤트 처리(20·21) ✅ (아웃박스 테이블 대신 커밋 뒤 발행 + 원장 기반 누락 대사, 사용자 결정)
-7. Redisson 분산락
+7. Redisson 분산락 ✅ (21a, 한 계좌에 몰린 거래를 커넥션 밖에서 줄 세움)
 8. Spring Batch 외부 은행 정산 파일 대사
 9. FEP·금융 공동망 전문 통신(3.5부·3.6부). MSA·Kafka 뒤로 미룬다
 
@@ -587,6 +587,11 @@ HTTP 타행 송금(13~15)에서 "결과 모름 · 재시도 · 보상"을 먼저
 - 재현: 같은 메시지를 두 번 소비 → 알림 두 번
 - 통과 기준: 같은 메시지를 두 번 받아도 처리는 1번
 
+### 21a. 한 계좌 몰림 — Redisson 계좌 락 ✅ (`21a-account-lock.md`)
+- 개념: DB 행 락은 커넥션을 쥔 채 기다린다 → 한 계좌에 몰리면 커넥션 풀이 바닥나 다른 계좌까지 멈춘다. 트랜잭션 전에 Redis 락으로 줄 세우고 정합성은 DB 락이 지킨다. Redis 장애 때는 DB 락만으로 진행(fail-open, 사용자 결정)
+- 재현: 한 계좌 행 락을 쥔 동안 그 계좌 입금 12건 → 다른 계좌 입금이 1초 안에 끝나지 않음
+- 통과 기준: 같은 상황에서 다른 계좌 입금이 1초 안에 끝나고, 몰린 계좌는 DB 락에서 한 건만 기다린다
+
 ---
 
 ## 6부 — 보안·운영
```

### `account-service/src/main/java/com/pocketbank/account/domain/AccountLocks.java` (새)

**왜:** 계좌번호 순서로 하나씩 잡고(교착 방지), 못 잡으면 409, Redis 오류면 락 없이 진행(fail-open)·알림 한 번, 해제 실패는 경고만. 요청별 주인·유지 시간·해시 키는 위 "Redisson 동작" 참고.

```diff
diff --git a/account-service/src/main/java/com/pocketbank/account/domain/AccountLocks.java b/account-service/src/main/java/com/pocketbank/account/domain/AccountLocks.java
new file mode 100644
index 0000000..75b2d6e
--- /dev/null
+++ b/account-service/src/main/java/com/pocketbank/account/domain/AccountLocks.java
@@ -0,0 +1,151 @@
+package com.pocketbank.account.domain;
+
+import com.pocketbank.shared.BusinessException;
+import com.pocketbank.shared.ErrorCode;
+import java.nio.charset.StandardCharsets;
+import java.security.MessageDigest;
+import java.security.NoSuchAlgorithmException;
+import java.time.Duration;
+import java.util.ArrayList;
+import java.util.Arrays;
+import java.util.HexFormat;
+import java.util.List;
+import java.util.concurrent.CompletionException;
+import java.util.concurrent.ExecutionException;
+import java.util.concurrent.ThreadLocalRandom;
+import java.util.concurrent.TimeUnit;
+import java.util.concurrent.atomic.AtomicBoolean;
+import java.util.function.Supplier;
+import org.redisson.api.RFuture;
+import org.redisson.api.RLock;
+import org.redisson.api.RedissonClient;
+import org.redisson.client.RedisException;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.stereotype.Component;
+
+// 계좌 단위 Redis 락. 트랜잭션을 열기 전에 잡아, 같은 계좌를 기다리는 요청이 DB 커넥션을 쥔 채 줄 서지 않게 한다
+// 돈의 정합성은 DB 행 락이 지킨다. Redis 가 없으면 이 락만 건너뛰고 거래한다
+@Component
+public class AccountLocks {
+
+    private static final Logger log = LoggerFactory.getLogger(AccountLocks.class);
+    private static final String KEY_PREFIX = "pocketbank:account-lock:";
+
+    private final RedissonClient redisson;
+    private final AccountAlerts alerts;
+    private final Duration waitTime;
+    private final Duration leaseTime;
+    private final AtomicBoolean unavailable = new AtomicBoolean();
+
+    AccountLocks(RedissonClient redisson, AccountAlerts alerts, AccountLockProperties properties) {
+        this.redisson = redisson;
+        this.alerts = alerts;
+        this.waitTime = properties.waitTime();
+        this.leaseTime = properties.leaseTime();
+    }
+
+    // 함정: 트랜잭션 안에서 부르면 커넥션을 쥔 채 기다려 소용이 없다. @Transactional 서비스를 부르는 바깥에서 쓴다
+    // 함정: 락 주인은 요청마다 새로 정한다. 스레드로 정하면 못 푼 락을 같은 요청 스레드가 재진입으로 다시 잡아 계속 늘린다
+    public <T> T withAccounts(Supplier<T> work, String... accountNumbers) {
+        long owner = ThreadLocalRandom.current().nextLong();
+        List<RLock> held = new ArrayList<>();
+        boolean acquired;
+        try {
+            acquired = lockInOrder(accountNumbers, owner, held);
+        } catch (RedisException e) {
+            unlockAll(held, owner);
+            markUnavailable(e);
+            return work.get();
+        } catch (InterruptedException e) {
+            unlockAll(held, owner);
+            Thread.currentThread().interrupt();
+            throw new BusinessException(ErrorCode.SERVICE_BUSY);
+        }
+        if (!acquired) {
+            unlockAll(held, owner);
+            throw new BusinessException(ErrorCode.CONCURRENT_TRANSACTION);
+        }
+        markAvailable();
+        try {
+            return work.get();
+        } finally {
+            unlockAll(held, owner);
+        }
+    }
+
+    // 계좌번호 순서로 하나씩 잡는다. 모두 같은 순서로 잡아 서로 기다리는 고리가 생기지 않는다
+    // 함정: Redisson MultiLock 은 Redis 오류를 "못 잡음"으로 바꿔, Redis 장애 때 모든 거래를 거절한다
+    // 함정: 유지 시간을 비우면 자동 연장(watchdog)이 돌아, 인스턴스가 락을 쥔 채 죽으면 오래 남는다
+    private boolean lockInOrder(String[] accountNumbers, long owner, List<RLock> held) throws InterruptedException {
+        long deadline = System.nanoTime() + waitTime.toNanos();
+        for (String number : Arrays.stream(accountNumbers).sorted().toList()) {
+            RLock lock = redisson.getLock(key(number));
+            long remainingMillis = Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
+            if (!await(lock.tryLockAsync(remainingMillis, leaseTime.toMillis(), TimeUnit.MILLISECONDS, owner))) {
+                return false;
+            }
+            held.add(lock);
+        }
+        return true;
+    }
+
+    // 함정: 거래는 이미 커밋됐을 수 있다. 여기서 던지면 반영된 거래를 실패로 응답한다. 못 푼 락은 유지 시간이 지나면 풀린다
+    // 키가 이미 없으면(유지 시간 초과, Redis 재시작) IllegalMonitorStateException 이 난다
+    private static void unlockAll(List<RLock> held, long owner) {
+        for (RLock lock : held.reversed()) {
+            try {
+                await(lock.unlockAsync(owner));
+            } catch (RedisException | IllegalMonitorStateException e) {
+                log.warn(
+                        "account lock release failed, it expires by itself cause={}",
+                        e.getClass().getSimpleName());
+            } catch (InterruptedException e) {
+                Thread.currentThread().interrupt();
+                log.warn("account lock release interrupted, it expires by itself");
+            }
+        }
+    }
+
+    // 함정: 실패는 ExecutionException 이 여러 겹 감싸서 온다. 벗겨야 Redis 장애(RedisException)로 알아본다
+    private static <V> V await(RFuture<V> future) throws InterruptedException {
+        try {
+            return future.get();
+        } catch (ExecutionException e) {
+            Throwable cause = e.getCause();
+            while ((cause instanceof ExecutionException || cause instanceof CompletionException)
+                    && cause.getCause() != null) {
+                cause = cause.getCause();
+            }
+            if (cause instanceof RuntimeException runtime) {
+                throw runtime;
+            }
+            throw new IllegalStateException(cause);
+        }
+    }
+
+    // 함정: Redisson 은 명령이 늦으면 키를 넣어 ERROR 로그를 남긴다. 키에 계좌번호를 그대로 두지 않는다
+    static String key(String accountNumber) {
+        try {
+            byte[] digest = MessageDigest.getInstance("SHA-256").digest(accountNumber.getBytes(StandardCharsets.UTF_8));
+            return KEY_PREFIX + HexFormat.of().formatHex(digest);
+        } catch (NoSuchAlgorithmException e) {
+            throw new IllegalStateException(e);
+        }
+    }
+
+    // 장애가 이어지는 동안 거래마다 알리지 않고 끊긴 순간에 한 번만 알린다
+    private void markUnavailable(RedisException e) {
+        if (unavailable.compareAndSet(false, true)) {
+            String cause = e.getClass().getSimpleName();
+            log.warn("account lock unavailable, continuing with database locks only cause={}", cause);
+            alerts.reportAccountLockUnavailable(cause);
+        }
+    }
+
+    private void markAvailable() {
+        if (unavailable.compareAndSet(true, false)) {
+            log.info("account lock available again");
+        }
+    }
+}
```

### `account-service/src/main/java/com/pocketbank/account/domain/AccountLockConfig.java` (새)

**왜:** Redis 없이도 앱이 뜨게 lazy 초기화, 장애 때 거래마다 늦어지지 않게 재시도 0회·상한 500ms.

```diff
diff --git a/account-service/src/main/java/com/pocketbank/account/domain/AccountLockConfig.java b/account-service/src/main/java/com/pocketbank/account/domain/AccountLockConfig.java
new file mode 100644
index 0000000..db27e71
--- /dev/null
+++ b/account-service/src/main/java/com/pocketbank/account/domain/AccountLockConfig.java
@@ -0,0 +1,26 @@
+package com.pocketbank.account.domain;
+
+import org.redisson.Redisson;
+import org.redisson.api.RedissonClient;
+import org.redisson.config.Config;
+import org.springframework.boot.context.properties.EnableConfigurationProperties;
+import org.springframework.context.annotation.Bean;
+import org.springframework.context.annotation.Configuration;
+
+@Configuration(proxyBeanMethods = false)
+@EnableConfigurationProperties(AccountLockProperties.class)
+class AccountLockConfig {
+
+    // 함정: Redis 가 없어도 앱이 떠야 한다(lazy). 다시 시도하면 Redis 장애 동안 거래마다 그만큼 늦어진다
+    @Bean(destroyMethod = "shutdown")
+    RedissonClient accountLockRedisson(AccountLockProperties properties) {
+        int timeoutMillis = Math.toIntExact(properties.redisTimeout().toMillis());
+        Config config = new Config().setLazyInitialization(true);
+        config.useSingleServer()
+                .setAddress(properties.redisAddress())
+                .setConnectTimeout(timeoutMillis)
+                .setTimeout(timeoutMillis)
+                .setRetryAttempts(0);
+        return Redisson.create(config);
+    }
+}
```

### `account-service/src/main/java/com/pocketbank/account/domain/AccountLockProperties.java` (새)

**왜:** 설정이 빠지면 첫 거래에서 NPE 대신 시작할 때 실패하게 검증한다.

```diff
diff --git a/account-service/src/main/java/com/pocketbank/account/domain/AccountLockProperties.java b/account-service/src/main/java/com/pocketbank/account/domain/AccountLockProperties.java
new file mode 100644
index 0000000..2ac835f
--- /dev/null
+++ b/account-service/src/main/java/com/pocketbank/account/domain/AccountLockProperties.java
@@ -0,0 +1,15 @@
+package com.pocketbank.account.domain;
+
+import jakarta.validation.constraints.NotBlank;
+import jakarta.validation.constraints.NotNull;
+import java.time.Duration;
+import org.springframework.boot.context.properties.ConfigurationProperties;
+import org.springframework.validation.annotation.Validated;
+
+@Validated
+@ConfigurationProperties(prefix = "pocketbank.account-lock")
+record AccountLockProperties(
+        @NotBlank String redisAddress,
+        @NotNull Duration waitTime,
+        @NotNull Duration leaseTime,
+        @NotNull Duration redisTimeout) {}
```

## 테스트

| 테스트 | 무엇을 보나 |
|---|---|
| `HotAccountTest` (새) | 재현. 한 계좌 행 락을 쥔 동안 그 계좌 입금 12건 → 다른 계좌 입금 1초 안, DB 락 대기 1건, 끝나면 12건 모두 반영. 대기 상한은 30초로 늘려 둔다(운영값 1초면 재는 동안 줄 선 요청이 409) |
| `AccountApiLockTest` (새) | 쥔 계좌로는 입금·출금·이체(받는 계좌)·취소·보류가 락에서 409, 다른 계좌는 락을 지나 DB까지 간다 |
| `AccountLocksTest` (새) | 접속 거부 Redis로 클라이언트 생성·두 거래 진행·알림 한 번·로그에 계좌번호 없음 / 회복 뒤 다음 장애에 다시 알림 / 유지 시간 ≤ 15초 / 해제 실패(IMSE·Redis 오류)여도 결과 반환 / 계좌번호 순서로 잡음 / 같은 스레드여도 요청마다 다른 주인 / 키에 계좌번호 없음 / 상한 넘게 쥐면 409·거래 안 함·다른 계좌는 통과 / 두 계좌 중 하나 못 잡으면 잡은 쪽도 놓음·같은 계좌 두 번은 두 번 풀림 |
| `AccountAlertsTest` | 새 알림의 문구·수준(WARNING)·fingerprint·태그 |
| `AccountDomainTestConfig` | `AccountLocks`·`AccountLockConfig`·`AccountAlerts`·`ErrorReporter` 추가(정문이 락을 쓴다) |
| `TestcontainersConfiguration` | Redis 컨테이너(`redis:8.6-alpine`)와 주소 속성 |
| `AccountLockKeys` (새) | 다른 패키지 테스트가 락 키를 만드는 도우미 |

## 검증

- `./gradlew check` 종료 코드 0. 테스트 684개(common-web 51, account 482, interbank 70, channel 61, notification 11, system-test 5, fake-bank 4)
- 재현 실패 → 통과: `HotAccountTest` 고치기 전 `TimeoutException` → 통과. `AccountLocksTest` 첫 판에서 MultiLock fail-closed(`CONCURRENT_TRANSACTION`), 비동기 예외 두 겹(`IllegalStateException`)을 발견해 고침
- 돌연변이 13개 모두 잡힘: 정렬 제거, Redis 오류 때 던짐(fail-closed), 못 잡았을 때 잡은 락 남김, 매번 알림, 회복 안 함, IMSE 안 잡음, 주인 = 스레드, watchdog, 평문 키, 예외 안 벗김, 입금 락 없음, 이체 한쪽만, 보류 락 없음
- 지운 코드: `distinct()`는 돌연변이에서 살아남았다(재진입으로 두 번 잡고 두 번 풀려 문제가 없다). 필요 없는 방어라 지웠다
- 비판 에이전트 2개(반례만): 아래 반영

## 검토 결과

**MUST FIX (고침)**
- Redisson 연장 실패 로그에 계좌번호(키) → watchdog 끔(`lease-time`), 키를 해시로
- 대기 중 응답 초과 ERROR 로그에도 키가 들어감 → 키 해시
- 스레드 주인 + 해제 실패 → 같은 스레드 재진입으로 고아 락이 계속 연장 → 요청별 주인

**SHOULD IMPROVE (고침)**
- 대기 상한 3초 + 트랜잭션 10초가 채널계 읽기 상한 12초를 넘음 → `wait-time: 1s`(1초 + 10초 + Redis 0.5초)
- 인스턴스가 락을 쥔 채 죽으면 30초 409 → 유지 시간 15초
- `AccountLockProperties` 검증 없음 → `@Validated` + `@NotNull`/`@NotBlank`
- 감싼 경로 중 입금만 검증 → `AccountApiLockTest`로 다섯 경로 모두
- 테스트 이름("앱이 뜨고")이 증명 내용과 다름, 주석 중복·진행 이력 → 고침

**DEFER**
- 락을 **기다리는 도중** Redis가 죽으면 Redisson이 예외 대신 false를 돌려준다(`RedissonLock.tryLock` 대기 루프의 예외 표, javap 확인). 그때 기다리던 요청은 409를 받고 알림도 가지 않는다. 새로 오는 요청은 첫 시도에서 예외를 받아 fail-open으로 간다. 대기 상한이 1초라 영향은 장애 시작 1초 안에 줄 서 있던 요청이다. 구분하려면 `tryLock(0)` 폴링을 직접 짜야 해서 미룬다
- system-test는 account-service를 Redis 없이 띄운다(`RunningServices`). 늘 fail-open으로 돌고 개발자 compose Redis(6379)가 떠 있으면 그걸 같이 쓸 수 있다. system-test 단계에서 Redis 컨테이너를 붙인다
- 멱등 재요청(이미 커밋된 같은 키)도 Redis 락 뒤에 줄 선다. 몰린 계좌에서는 결과 확인 재요청이 409를 받을 수 있다(돈은 맞다). 락 전에 멱등 결과를 먼저 보는 방안은 커넥션을 잠깐 써서 보류
- 커넥션 대기(3초)까지 더하면 채널계 12초를 넘을 수 있다(1 + 3 + 10). 이번 변경 전에도 3 + 10으로 넘고 있었다. 채널계 단계에서 읽기 상한 근거를 다시 맞춘다
- 대외계 보류 읽기 상한 5초: 락 대기 1초 + DB 락 3초 안이라 이번 변경으로 넘지는 않는다. settle·release·void와 취소의 상대 계좌는 Redis 락 없이 DB 락만 쓴다(계좌를 DB에서 읽어야 알 수 있다)
- Redis가 오락가락하면 끊길 때마다 알림. 시간 창(예: 5분) 묶음은 운영에서 실제로 보이면 넣는다

**ALTERNATIVE**
- 키 해시는 SHA-256이라 계좌번호 공간(10^10)이면 거꾸로 맞출 수 있다. 로그에 평문이 남지 않게 하는 정도다. 비밀 키를 둔 HMAC이나 Redis 인증·ACL은 운영 보안 레슨(23)에서
- `getFairLock`(도착 순서 보장): 지금 비공정 락이라 계속 몰리면 먼저 온 요청이 1초 뒤 409를 받을 수 있다. 공정 락은 Redis 명령이 더 무겁다
- 계좌별 세마포어로 바로 거절하는 방식

**KEEP**
- Redis 락과 DB 락 사이 교착 없음: Redis 락은 항상 트랜잭션 전에 계좌번호 순서로, DB 락을 쥔 쪽은 Redis를 기다리지 않는다(두 에이전트 모두 반례 못 찾음)
- 해제 실패는 경고만: 거래는 이미 커밋됐다. 남은 락은 유지 시간(15초) 뒤 풀린다
- 응답·Sentry로 계좌번호가 나가는 경로 없음: 거절은 `BusinessException`, 알림 태그는 예외 종류 이름만

## 바뀐 파일

- 운영: `account-service/build.gradle.kts`, `AccountApi.java`, `domain/AccountAlerts.java`, `domain/AccountLocks.java`(새), `domain/AccountLockConfig.java`(새), `domain/AccountLockProperties.java`(새), `application.yml`, `compose.yaml`
- 테스트: `HotAccountTest`(새), `AccountApiLockTest`(새), `domain/AccountLocksTest`(새), `domain/AccountLockKeys`(새), `domain/AccountAlertsTest`, `domain/AccountDomainTestConfig`, `TestcontainersConfiguration`
- 문서: `ROADMAP.md`(진행 순서 7 ✅, 레슨 21a), 이 문서

## 남은 작업

- 기존 로컬 compose를 쓰는 경우 `docker compose up -d redis`로 Redis를 새로 띄운다(없어도 거래는 된다. 몰림 보호와 알림만 다르다)
- 다음: Spring Batch 외부 은행 정산 파일 대사
