# 레슨 13 · 타행 송금 ①-b 14번 전 정리 (서비스 분리, transfer 모듈, 보류 대사, 시간대 상수)

- 범위: 사용자가 지정한 다섯 가지만. 동작은 그대로이고, 대사에 보류 검사가 하나 늘었다
- 상태: 푸시
- 하지 않은 것(사용자 지정): ReversalService 분리, ErrorReporter 개편, 값 객체, 원장·거래 내역 분리, 패키지 세분화. `once()`는 손대지 않았다(타행 송금은 `once()`를 쓰지 않는다)

---

## 1. `InterbankTransferService` 분리

`AccountService`에서 타행 송금 메서드 셋(`requestInterbankTransfer`·`completeInterbankTransfer`·`interbankTransfer`)과 `toInterbankResult`를 그대로 옮겼다. 트랜잭션 경계(메서드마다 `@Transactional`), 잠금 순서(요청: 멱등키 → 계좌, 반영: 송금 건 → 계좌 → 영업일), 멱등 처리는 바뀌지 않았다. `AccountApi`가 두 서비스를 부르는 정문으로 남는다.

- 요청 해시용 금액 표기 `normalize`는 두 서비스가 함께 쓰여 `IdempotencyStore.normalizeAmount`로 옮겼다(해시를 만드는 곳)
- 계좌 잠금 조회 `lockAccount`(세 줄)는 두 서비스에 하나씩 둔다. 공통 부품을 만들 만큼 크지 않다
- `AccountService`는 `InterbankTransferRepository`에 더 이상 의존하지 않는다

```java
package com.pocketbank.account.domain;

import com.pocketbank.account.IdempotencyKey;
import com.pocketbank.account.InterbankTransferOutcome;
import com.pocketbank.account.InterbankTransferRequested;
import com.pocketbank.account.InterbankTransferResult;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

// 타행 송금의 계정계 쪽: 보류(요청), 상대 은행 결과 반영, 상태 조회. 상대 은행 호출은 transfer 모듈이 트랜잭션 밖에서 한다
@Service
public class InterbankTransferService {

    private final AccountRepository accountRepository;
    private final InterbankTransferRepository interbankTransferRepository;
    private final JournalEntryRepository journalEntryRepository;
    private final DailyTransferLimit dailyTransferLimit;
    private final IdempotencyStore idempotencyStore;
    private final BusinessCalendar businessCalendar;
    private final Clock clock;

    public InterbankTransferService(
            AccountRepository accountRepository,
            InterbankTransferRepository interbankTransferRepository,
            JournalEntryRepository journalEntryRepository,
            DailyTransferLimit dailyTransferLimit,
            IdempotencyStore idempotencyStore,
            BusinessCalendar businessCalendar,
            Clock clock) {
        this.accountRepository = accountRepository;
        this.interbankTransferRepository = interbankTransferRepository;
        this.journalEntryRepository = journalEntryRepository;
        this.dailyTransferLimit = dailyTransferLimit;
        this.idempotencyStore = idempotencyStore;
        this.businessCalendar = businessCalendar;
        this.clock = clock;
    }

    // 멱등 기록의 요청 내용. 필드 이름·순서가 해시에 들어가 바꾸면 예전 기록과 다른 요청이 된다
    private record InterbankTransferRequest(
            String fromAccountNumber, String toBankCode, String toAccountNumber, String amount) {}

    // 타행 송금 1단계: 돈을 보류하고 송금 건(PENDING)을 남긴다. 상대 은행 호출은 이 트랜잭션이 커밋된 뒤에 한다
    // 같은 키로 다시 오면 새로 보류하지 않고 그 송금 건의 지금 상태를 돌려준다
    // … requestInterbankTransfer / completeInterbankTransfer / interbankTransfer: ① 과 같은 코드
}
```

## 2. `transfer` 모듈

`InterbankTransferFlow`를 `channel.api`에서 새 모듈 `com.pocketbank.transfer`로 옮기고 public 으로 열었다. 14번의 상태 조회·복구 작업, 나중의 Kafka 소비자·반환 보상이 같은 흐름을 부른다. 채널계에 두면 다른 진입점이 채널계(웹 계층)를 거쳐야 한다.

- 의존 방향: 채널계 → 송금 → (계정계, 대외계). 채널계는 이제 대외계를 직접 쓰지 않아 `allowedDependencies`에서 `external`을 뺐다
- `ModularityTest`(Spring Modulith 검증)가 통과한다

```java
/**
 * 송금 (transfer) — 계정계와 대외계를 잇는 타행 송금 흐름. 보류(계정계) → 상대 은행 호출(대외계) → 결과 반영(계정계).
 *
 * <ul>
 *   <li>요청 API(채널계), 상태 조회·복구 작업, 이벤트 소비자가 같은 흐름을 쓴다
 *   <li>트랜잭션을 열지 않는다. 각 단계가 계정계에서 따로 커밋하고, 상대 은행은 그 사이 트랜잭션 밖에서 부른다
 * </ul>
 */
@ApplicationModule(
        displayName = "송금 (transfer)",
        allowedDependencies = {"account", "external", "shared"})
package com.pocketbank.transfer;

import org.springframework.modulith.ApplicationModule;
```

## 3. 보류 대사

계좌의 `held_amount`가 그 계좌의 PENDING·UNKNOWN 송금 금액 합계와 같은지 매일 대사 작업에서 본다. 어긋나면 ERROR 로그(내부 id) + Sentry `hold amount mismatch`(건수, fingerprint 고정).
- 보류가 더 크면: 해제를 빠뜨려 돈이 영원히 묶인다
- 보류가 더 작으면: 보류 없이 송금이 나가 지급 가능 잔액이 부풀었다
- 쿼리 한 문장이라 한 시점 스냅샷을 읽는다. 대사 중에 들어온 송금 때문에 거짓 경보가 나지 않는다

## 4. `BANK_ZONE` → `BusinessCalendar`

이체 한도 클래스에 있던 은행 시간대 상수를 달력으로 옮겼다(11b에서 미뤄 둔 것). 쓰는 곳: 한도의 하루, 영업일 전환의 오늘.

## 5. ROADMAP 멱등 책임

모듈 표가 "채널계: 멱등"이라고 적고 있었지만 실제로는 계정계 `IdempotencyStore`가 잔액 변경과 같은 트랜잭션에서 키를 선점하고 결과를 재생한다. 채널계는 헤더를 받아 형식만 본다. 표와 레슨 9 개념 줄을 코드에 맞췄고 송금 모듈 행을 더했다.

## 운영 diff (기존 파일)

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java
index 9eebfbe..c7a0c84 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java
@@ -1,6 +1,7 @@
 package com.pocketbank.account.domain;
 
 import java.time.LocalDate;
+import java.time.ZoneId;
 import org.springframework.jdbc.core.simple.JdbcClient;
 import org.springframework.stereotype.Component;
 import org.springframework.transaction.annotation.Transactional;
@@ -10,6 +11,9 @@ import org.springframework.transaction.annotation.Transactional;
 @Component
 class BusinessCalendar {
 
+    // 은행의 달력 시간대. 저장은 UTC 라 하루(이체 한도)·오늘(영업일 전환)은 이 시간대로 바꿔 센다
+    static final ZoneId BANK_ZONE = ZoneId.of("Asia/Seoul");
+
     private final JdbcClient jdbcClient;
 
     BusinessCalendar(JdbcClient jdbcClient) {
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessDaySwitchJob.java b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessDaySwitchJob.java
index bfcae75..cc910b7 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessDaySwitchJob.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessDaySwitchJob.java
@@ -61,7 +61,7 @@ class BusinessDaySwitchJob {
     }
 
     private boolean switchToToday() {
-        LocalDate today = LocalDate.ofInstant(clock.instant(), DailyTransferLimit.BANK_ZONE);
+        LocalDate today = LocalDate.ofInstant(clock.instant(), BusinessCalendar.BANK_ZONE);
         LocalDate target = businessCalendar.firstBusinessDayOnOrAfter(today);
         if (!businessCalendar.advanceTo(target)) {
             log.debug("business day unchanged (target {})", target);
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java b/hyunsu/src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java
index 95e4c0d..7030fe2 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java
@@ -5,7 +5,7 @@ import org.springframework.jdbc.core.simple.JdbcClient;
 import org.springframework.stereotype.Component;
 import org.springframework.transaction.annotation.Transactional;
 
-// 대사: 계좌 잔액(accounts.balance)과 원장에서 계산한 잔액이 어긋난 계좌를 찾는다
+// 대사: 계좌 잔액(accounts.balance)이 원장과, 보류 금액(accounts.held_amount)이 결과를 기다리는 송금과 어긋난 계좌를 찾는다
 // 결과는 로그·알림에 남기므로 계좌번호가 아니라 내부 id 로 돌려준다
 // SQL 인 이유: 계정과목표(ledger_accounts)는 엔티티가 없고, 부호 집계(CASE·HAVING)는 SQL 한 문장이 더 읽기 쉽다
 @Component
@@ -34,4 +34,18 @@ class LedgerReconciliation {
                          ORDER BY a.id
                         """).query(Long.class).list();
     }
+
+    // 보류는 PENDING·UNKNOWN 송금이 묶은 돈이다. 어긋나면 돈이 영원히 묶이거나(해제 누락) 보류 없이 송금이 나간다
+    @Transactional(readOnly = true)
+    List<Long> findHoldMismatchedAccountIds() {
+        return jdbcClient.sql("""
+                        SELECT a.id
+                          FROM accounts a
+                          LEFT JOIN interbank_transfers t
+                                 ON t.account_id = a.id AND t.status IN ('PENDING', 'UNKNOWN')
+                         GROUP BY a.id
+                        HAVING a.held_amount <> COALESCE(SUM(t.amount), 0)
+                         ORDER BY a.id
+                        """).query(Long.class).list();
+    }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/ReconciliationJob.java b/hyunsu/src/main/java/com/pocketbank/account/domain/ReconciliationJob.java
index 11b0a37..a65ff10 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/ReconciliationJob.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/ReconciliationJob.java
@@ -7,7 +7,7 @@ import org.slf4j.LoggerFactory;
 import org.springframework.scheduling.annotation.Scheduled;
 import org.springframework.stereotype.Component;
 
-// 하루 한 번 시산표와 계좌 대사를 돌려, 원장 차대가 맞지 않거나 계좌 잔액이 원장과 어긋나면 알린다
+// 하루 한 번 시산표와 계좌 대사를 돌려, 원장 차대가 맞지 않거나 계좌 잔액·보류 금액이 어긋나면 알린다
 @Component
 class ReconciliationJob {
 
@@ -29,6 +29,7 @@ class ReconciliationJob {
     void run() {
         checkTrialBalance();
         reconcileAccounts();
+        reconcileHolds();
     }
 
     private void checkTrialBalance() {
@@ -56,4 +57,14 @@ class ReconciliationJob {
         log.error("ledger balance mismatch count={} accountIds={}", accountIds.size(), accountIds);
         errorReporter.reportLedgerMismatch(accountIds.size());
     }
+
+    private void reconcileHolds() {
+        List<Long> accountIds = ledgerReconciliation.findHoldMismatchedAccountIds();
+        if (accountIds.isEmpty()) {
+            log.info("hold reconciliation ok");
+            return;
+        }
+        log.error("hold mismatch count={} accountIds={}", accountIds.size(), accountIds);
+        errorReporter.reportHoldMismatch(accountIds.size());
+    }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/package-info.java b/hyunsu/src/main/java/com/pocketbank/channel/package-info.java
index 3666362..fe74746 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/package-info.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/package-info.java
@@ -2,13 +2,13 @@
  * 채널계 (channel) — 고객 접점. 앱·웹이 호출하는 REST API, 요청 검증, 멱등키, 인증.
  *
  * <ul>
- *   <li>계정계 · 대외계를 부를 수 있다. 단, 각 모듈의 공개 API(루트 패키지의 public 타입)로만
+ *   <li>계정계 · 송금을 부를 수 있다. 단, 각 모듈의 공개 API(루트 패키지의 public 타입)로만. 대외계는 송금 모듈을 거친다
  *   <li>잔액을 직접 바꾸지 않는다. 돈의 변경은 항상 계정계에 요청한다
  * </ul>
  */
 @ApplicationModule(
         displayName = "채널계 (channel)",
-        allowedDependencies = {"account", "external", "shared"})
+        allowedDependencies = {"account", "transfer", "shared"})
 package com.pocketbank.channel;
 
 import org.springframework.modulith.ApplicationModule;
diff --git a/hyunsu/src/main/java/com/pocketbank/external/package-info.java b/hyunsu/src/main/java/com/pocketbank/external/package-info.java
index 2a22ab1..1f6aebd 100644
--- a/hyunsu/src/main/java/com/pocketbank/external/package-info.java
+++ b/hyunsu/src/main/java/com/pocketbank/external/package-info.java
@@ -2,7 +2,7 @@
  * 대외계 (external) — 타 은행 · 기관 연동. 타임아웃 · 재시도 · 결과 조회.
  *
  * <ul>
- *   <li>계정계 · 채널계에 의존하지 않는다. 외부와 통신만 하고, 결과는 호출한 쪽(채널계)이 계정계에 반영한다
+ *   <li>계정계 · 채널계에 의존하지 않는다. 외부와 통신만 하고, 결과는 호출한 쪽(송금 모듈)이 계정계에 반영한다
  *   <li>외부 장애가 계정계로 번지지 않게 하는 경계
  * </ul>
  */
```

새 파일: `account/domain/InterbankTransferService.java`(위), `transfer/package-info.java`(위), `transfer/InterbankTransferFlow.java`(① 코드에서 패키지와 `public`만 바뀜). 그 밖에 `AccountService`(타행 송금 메서드 삭제, `normalize` → `IdempotencyStore.normalizeAmount`), `IdempotencyStore`(`normalizeAmount`), `AccountApi`(새 서비스 주입), `DailyTransferLimit`(상수 삭제), `ErrorReporter`(`reportHoldMismatch`), `AccountController`(import)

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `LedgerReconciliationTest` | 보류 = PENDING·UNKNOWN 합계면 맞음(성공한 송금은 빠짐), 송금 없이 보류만 있으면 찾음 |
| `ReconciliationJobTest` | 보류 불일치면 건수를 알리고 로그에는 id만 |
| `InterbankTransferServiceTest`, `AccountConcurrencyTest`, `LedgerReconciliationTest` | 타행 송금 호출을 `InterbankTransferService`로 |
| `AccountDomainTestConfig` | `InterbankTransferService` 빈 |
| `InterbankTransferFlowTest` | `transfer` 패키지로 이동 |
| `AccountControllerErrorTest` | 흐름 import 경로 |
| `BusinessDaySwitchJobTest`, `BusinessDaySwitchJobCommitTest` | `BusinessCalendar.BANK_ZONE` |

## 검증

- `./gradlew check` 종료 코드 0, 테스트 523개 통과(`ModularityTest` 포함)
- 재현: 보류 대사 테스트는 대사 메서드가 없어 컴파일 실패 → 구현 뒤 통과
- 돌연변이: 보류 대사에서 UNKNOWN을 빼면 `보류_금액이_결과를_기다리는_송금_합계와_같으면_어긋나지_않는다`가 실패. 되돌림
- 서브 에이전트 리뷰는 하지 않았다. 동작을 바꾸지 않는 이동이고, 새 로직은 대사 쿼리 하나라 테스트·돌연변이로 확인했다

## 남은 작업

- 바로 다음: 14번 상태 조회와 송금 복구
