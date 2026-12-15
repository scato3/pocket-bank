# 레슨 26 · 성능 2단계 — 대사를 원장 전체가 아니라 마감 뒤만 읽게

- 상태: 커밋 전
- 측정 근거: `26-perf-1-query-10m.md` (원장 2천만 줄에서 대사가 `statement_timeout` 5초에 실패)

## 문제

밤마다 도는 대사(`ReconciliationJob`)가 불균형 전표·계좌 잔액·시산표를 매번 원장 전체로 다시 계산했다. 원장 2천만 줄에서 불균형 전표 검사가 17초라 앱 커넥션의 문장 상한(5초)에 걸려 실패했다. 대사가 조용히 멈추면 잔액과 원장이 어긋나도 아무도 모른다. 일 마감의 하루치 검사도 `accounting_date` 인덱스가 없어 전표 전체를 훑었다.

## 결정 (사용자, 2026-12-15)

- **매일 증분 + 주 1회 전수.** 매일은 마지막 마감 잔액 + 그 뒤 원장만 본다. 일요일 04:00 에 원장 전체를 다시 읽는 전수 대사를 따로 돌린다
- 이유: 마감한 날은 마감 전에 차대 검사를 통과했고 앱 계정은 원장을 고치거나 지울 수 없다. 다만 줄을 **덧붙일** 수는 있어, 마감한 날 전표에 버그로 줄이 붙으면 매일 대사는 못 본다. 그 경우를 늦어도 일주일 안에 전수 대사가 잡는다

구현에서 정한 것:

| 항목 | 정한 것 | 이유 |
|---|---|---|
| 마감일 전달 | 먼저 읽어 값으로 | 하위 쿼리로 두면 플래너가 범위를 몰라 원장 전체를 훑는 계획(2.0s) |
| 동시 마감 | 마감 잔액을 마지막 마감일까지로 묶음 | 격리 수준(REPEATABLE READ)에 기대지 않고 쿼리 하나로 맞다. 처음엔 RR 로 했다가 리뷰에서 "다른 트랜잭션에 합류하면 RR 이 조용히 무시된다"는 지적을 받고 바꿨다 |
| 상한 | 대사만 SET LOCAL 로 늘림(매일 2분·전수 20분) | 요청 처리 상한(5초)은 그대로 두고, 대사는 계좌·원장 수에 비례하니 배치 상한을 따로 둔다 |
| 실행 계획 | 계정계 커넥션에 `random_page_cost=1.1` | 기본 4 는 HDD 기준. compose 에만 두면 테스트·운영에 안 걸려 앱 커넥션 옵션에 둔다 |

## 운영 코드 (git diff 그대로, 테스트 코드 제외)

### `account-service/src/main/java/com/pocketbank/account/domain/DailyClosing.java`

**왜:** 마지막 마감일 조회. 매일 대사가 "이 날 뒤만" 보는 기준이다.

```diff
diff --git a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/DailyClosing.java b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/DailyClosing.java
index 843105d..3373d8a 100644
--- a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/DailyClosing.java
+++ b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/DailyClosing.java
@@ -4,6 +4,7 @@ import java.sql.Timestamp;
 import java.time.Clock;
 import java.time.LocalDate;
 import java.util.List;
+import java.util.Optional;
 import org.springframework.jdbc.core.simple.JdbcClient;
 import org.springframework.stereotype.Component;
 import org.springframework.transaction.annotation.Transactional;
@@ -22,6 +23,14 @@ class DailyClosing {
         this.clock = clock;
     }
 
+    @Transactional(readOnly = true)
+    Optional<LocalDate> lastClosedDate() {
+        return jdbcClient
+                .sql("SELECT business_date FROM daily_closings ORDER BY business_date DESC LIMIT 1")
+                .query(LocalDate.class)
+                .optional();
+    }
+
     // 마지막 마감 다음 날부터 현재 영업일 전날까지의 영업일과 전표가 있는 날(소급한 주말 회계일). 처음이면 가장 이른 회계일부터
     @Transactional(readOnly = true)
     List<LocalDate> findDatesToClose() {
```

### `account-service/src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java`

**왜:** 계좌 잔액 = 계좌의 마지막 마감 잔액 + 마감 뒤 원장. 원장 전체를 읽지 않는다. 마감 잔액을 마지막 마감일까지로 묶어, 마감일을 읽은 직후 다음 날 마감이 커밋돼도 그날 원장을 두 번 더하지 않는다(재현 테스트로 거짓 경보 확인 → 수정).

```diff
diff --git a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java
index 10f13ae..d383c77 100644
--- a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java
+++ b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java
@@ -1,6 +1,8 @@
 package com.pocketbank.account.domain;
 
+import java.time.LocalDate;
 import java.util.List;
+import java.util.Optional;
 import org.springframework.jdbc.core.simple.JdbcClient;
 import org.springframework.stereotype.Component;
 import org.springframework.transaction.annotation.Transactional;
@@ -12,9 +14,44 @@ import org.springframework.transaction.annotation.Transactional;
 class LedgerReconciliation {
 
     private final JdbcClient jdbcClient;
+    private final DailyClosing dailyClosing;
 
-    LedgerReconciliation(JdbcClient jdbcClient) {
+    LedgerReconciliation(JdbcClient jdbcClient, DailyClosing dailyClosing) {
         this.jdbcClient = jdbcClient;
+        this.dailyClosing = dailyClosing;
+    }
+
+    // 계좌의 마지막 마감 잔액 + 마지막 마감 뒤 회계일 원장. 원장 전체를 읽지 않는다
+    // 마감 잔액은 그날 거래가 있던 계좌만 남는다. 계좌의 마지막 마감 행 뒤로 마감한 날에는 그 계좌 거래가 없었다
+    // 함정: 마감 잔액도 lastClosed 까지만 본다. 마감일을 읽은 뒤 다음 날 마감이 커밋되면 그날 원장을 두 번 더해 거짓 경보가 난다
+    @Transactional(readOnly = true)
+    List<Long> findMismatchedAccountIdsSinceLastClosing() {
+        Optional<LocalDate> lastClosed = dailyClosing.lastClosedDate();
+        if (lastClosed.isEmpty()) {
+            return findMismatchedAccountIds();
+        }
+        return jdbcClient
+                .sql("""
+                        SELECT a.id
+                          FROM accounts a
+                          LEFT JOIN LATERAL (SELECT p.closing_balance
+                                               FROM daily_account_balances p
+                                              WHERE p.account_id = a.id AND p.business_date <= :lastClosed
+                                              ORDER BY p.business_date DESC
+                                              LIMIT 1) closed ON TRUE
+                          LEFT JOIN (SELECT l.account_id,
+                                            SUM(CASE WHEN l.side = la.normal_side THEN l.amount ELSE -l.amount END) AS change
+                                       FROM journal_entries e
+                                       JOIN journal_lines l ON l.journal_entry_id = e.id
+                                       JOIN ledger_accounts la ON la.code = l.ledger_account
+                                      WHERE e.accounting_date > :lastClosed AND l.ledger_account = 'CUSTOMER_DEPOSIT'
+                                      GROUP BY l.account_id) since ON since.account_id = a.id
+                         WHERE a.balance <> COALESCE(closed.closing_balance, 0) + COALESCE(since.change, 0)
+                         ORDER BY a.id
+                        """)
+                .param("lastClosed", lastClosed.get())
+                .query(Long.class)
+                .list();
     }
 
     // LEFT JOIN: 원장 줄이 하나도 없는 계좌도 원장 잔액 0 으로 비교한다
```

### `account-service/src/main/java/com/pocketbank/account/domain/ReconciliationJob.java`

**왜:** 매일(03:00)은 증분 검사, 일요일 04:00 은 원장 전체 전수 검사(사용자 결정). 둘 다 상한을 늘린 읽기 트랜잭션에서 읽고 알림(Sentry)은 트랜잭션을 닫은 뒤 보낸다. 리뷰 반영: 상한을 `@Value` 대신 설정 record 로 받고(잠금 시간 검증), 정상일 때 시산표 합계 로그를 되살리고, 불일치 id 는 앞 20개만 로그에 남긴다.

```diff
diff --git a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/ReconciliationJob.java b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/ReconciliationJob.java
index fbce44a..4aef4b6 100644
--- a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/ReconciliationJob.java
+++ b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/ReconciliationJob.java
@@ -1,70 +1,119 @@
 package com.pocketbank.account.domain;
 
+import java.time.Duration;
 import java.util.List;
 import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
+import org.springframework.boot.context.properties.EnableConfigurationProperties;
 import org.springframework.scheduling.annotation.Scheduled;
 import org.springframework.stereotype.Component;
 
-// 하루 한 번 시산표와 계좌 대사를 돌려, 원장 차대가 맞지 않거나 계좌 잔액·보류 금액이 어긋나면 알린다
+// 원장 차대가 맞지 않거나 계좌 잔액·보류 금액이 어긋나면 알린다
+// 매일은 마지막 마감 뒤만 본다. 원장 전체를 다시 읽는 전수 대사는 주 1회 따로 돈다
 @Component
+@EnableConfigurationProperties(ReconciliationProperties.class)
 class ReconciliationJob {
 
+    static final String LOCK = "PT30M";
+    static final String FULL_LOCK = "PT1H";
+    // 불일치가 수만 건이면 로그 한 줄이 MB 가 된다. 건수는 전부 알리고 id 는 앞부분만 남긴다
+    private static final int LOGGED_IDS = 20;
+
     private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);
 
     private final TrialBalance trialBalance;
     private final LedgerReconciliation ledgerReconciliation;
+    private final BatchReadTransaction batchReadTransaction;
     private final AccountAlerts alerts;
+    private final Duration timeout;
+    private final Duration fullTimeout;
 
-    ReconciliationJob(TrialBalance trialBalance, LedgerReconciliation ledgerReconciliation, AccountAlerts alerts) {
+    ReconciliationJob(
+            TrialBalance trialBalance,
+            LedgerReconciliation ledgerReconciliation,
+            BatchReadTransaction batchReadTransaction,
+            AccountAlerts alerts,
+            ReconciliationProperties properties) {
         this.trialBalance = trialBalance;
         this.ledgerReconciliation = ledgerReconciliation;
+        this.batchReadTransaction = batchReadTransaction;
         this.alerts = alerts;
+        this.timeout = properties.timeout();
+        this.fullTimeout = properties.fullTimeout();
     }
 
-    // 쿼리마다 한 문장이라 한 시점의 스냅샷을 읽는다. 도는 중에 들어온 거래 때문에 거짓 경보가 나지 않는다
+    // 쿼리마다 한 시점의 스냅샷을 읽어 도는 중에 들어온 거래로 거짓 경보가 나지 않는다. 알림(Sentry)은 트랜잭션을 닫은 뒤 보낸다
     @Scheduled(cron = "${pocketbank.reconciliation.cron}", zone = "Asia/Seoul")
-    @SchedulerLock(name = "reconciliation", lockAtMostFor = "PT30M")
+    @SchedulerLock(name = "reconciliation", lockAtMostFor = LOCK)
     void run() {
-        checkTrialBalance();
-        reconcileAccounts();
-        reconcileHolds();
+        DailyResult result = batchReadTransaction.run(
+                timeout,
+                () -> new DailyResult(
+                        trialBalance.findUnbalancedEntryIdsSinceLastClosing(),
+                        ledgerReconciliation.findMismatchedAccountIdsSinceLastClosing(),
+                        ledgerReconciliation.findHoldMismatchedAccountIds()));
+        reportUnbalancedEntries(result.unbalancedEntryIds());
+        reportMismatchedAccounts(result.mismatchedAccountIds());
+        reportHoldMismatches(result.holdMismatchedAccountIds());
+    }
+
+    @Scheduled(cron = "${pocketbank.reconciliation.full-cron}", zone = "Asia/Seoul")
+    @SchedulerLock(name = "full-reconciliation", lockAtMostFor = FULL_LOCK)
+    void runFull() {
+        FullResult result = batchReadTransaction.run(
+                fullTimeout,
+                () -> new FullResult(
+                        trialBalance.compute(),
+                        trialBalance.findUnbalancedEntryIds(),
+                        ledgerReconciliation.findMismatchedAccountIds()));
+        // 전표마다 차대가 맞으면 합계도 맞아, 합계가 어긋나면 아래 불균형 전표 알림이 함께 나간다. 합계는 로그로 남긴다
+        if (result.sheet().balanced()) {
+            log.info("trial balance ok total={}", result.sheet().totalDebit());
+        } else {
+            log.error(
+                    "trial balance mismatch totalDebit={} totalCredit={}",
+                    result.sheet().totalDebit(),
+                    result.sheet().totalCredit());
+        }
+        reportUnbalancedEntries(result.unbalancedEntryIds());
+        reportMismatchedAccounts(result.mismatchedAccountIds());
     }
 
-    private void checkTrialBalance() {
-        TrialBalance.Sheet sheet = trialBalance.compute();
-        List<Long> entryIds = trialBalance.findUnbalancedEntryIds();
-        if (sheet.balanced() && entryIds.isEmpty()) {
-            log.info("trial balance ok total={}", sheet.totalDebit());
+    private record DailyResult(
+            List<Long> unbalancedEntryIds, List<Long> mismatchedAccountIds, List<Long> holdMismatchedAccountIds) {}
+
+    private record FullResult(
+            TrialBalance.Sheet sheet, List<Long> unbalancedEntryIds, List<Long> mismatchedAccountIds) {}
+
+    private void reportUnbalancedEntries(List<Long> entryIds) {
+        if (entryIds.isEmpty()) {
+            log.info("journal entries balanced");
             return;
         }
-        log.error(
-                "trial balance mismatch totalDebit={} totalCredit={} unbalancedEntryCount={} entryIds={}",
-                sheet.totalDebit(),
-                sheet.totalCredit(),
-                entryIds.size(),
-                entryIds);
+        log.error("journal entries unbalanced count={} entryIds={}", entryIds.size(), first(entryIds));
         alerts.reportUnbalancedJournalEntries(entryIds.size());
     }
 
-    private void reconcileAccounts() {
-        List<Long> accountIds = ledgerReconciliation.findMismatchedAccountIds();
+    private void reportMismatchedAccounts(List<Long> accountIds) {
         if (accountIds.isEmpty()) {
             log.info("ledger reconciliation ok");
             return;
         }
-        log.error("ledger balance mismatch count={} accountIds={}", accountIds.size(), accountIds);
+        log.error("ledger balance mismatch count={} accountIds={}", accountIds.size(), first(accountIds));
         alerts.reportLedgerMismatch(accountIds.size());
     }
 
-    private void reconcileHolds() {
-        List<Long> accountIds = ledgerReconciliation.findHoldMismatchedAccountIds();
+    private void reportHoldMismatches(List<Long> accountIds) {
         if (accountIds.isEmpty()) {
             log.info("hold reconciliation ok");
             return;
         }
-        log.error("hold mismatch count={} accountIds={}", accountIds.size(), accountIds);
+        log.error("hold mismatch count={} accountIds={}", accountIds.size(), first(accountIds));
         alerts.reportHoldMismatch(accountIds.size());
     }
+
+    private static List<Long> first(List<Long> ids) {
+        return ids.subList(0, Math.min(LOGGED_IDS, ids.size()));
+    }
 }
```

### `account-service/src/main/java/com/pocketbank/account/domain/ReconciliationProperties.java` (새 파일)

**왜:** 대사 상한 설정. `@Value` 는 키가 빠지거나 잘못돼도 기동 때 못 잡는다(규칙 spring-config-properties, 레슨 20 에서 같은 이유로 고친 적 있다). 상한이 잠금(lockAtMostFor) 이상이면 대사가 도는 중에 잠금이 풀려 다른 인스턴스가 겹쳐 돌리므로 기동 때 막는다.

```java
package com.pocketbank.account.domain;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

// 대사 상한. 키가 빠지거나 잠금 시간 이상이면 앱 시작 때 실패한다
// 함정: 상한이 잠금(lockAtMostFor)보다 길면 대사가 도는 중에 잠금이 풀려 다른 인스턴스가 같은 대사를 겹쳐 돌린다
@ConfigurationProperties(prefix = "pocketbank.reconciliation")
record ReconciliationProperties(Duration timeout, Duration fullTimeout) {

    ReconciliationProperties {
        requireShorterThan("timeout", timeout, ReconciliationJob.LOCK);
        requireShorterThan("full-timeout", fullTimeout, ReconciliationJob.FULL_LOCK);
    }

    private static void requireShorterThan(String key, Duration value, String lock) {
        if (value == null || value.isNegative() || value.isZero() || value.compareTo(Duration.parse(lock)) >= 0) {
            throw new IllegalArgumentException(
                    "pocketbank.reconciliation." + key + " must be positive and shorter than the lock " + lock);
        }
    }
}
```

### `account-service/src/main/java/com/pocketbank/account/domain/TrialBalance.java`

**왜:** 마지막 마감 뒤 회계일 전표만 차대 검사. 마감일을 먼저 읽어 값으로 넘긴다. 같은 문장의 하위 쿼리로 두면 플래너가 범위를 몰라 전표 전체를 훑었다(측정 2.0s → 0.06~0.27s). 마감이 한 번도 없으면 전체를 본다.

```diff
diff --git a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/TrialBalance.java b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/TrialBalance.java
index e2a3f8b..3d65cee 100644
--- a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/TrialBalance.java
+++ b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/TrialBalance.java
@@ -13,9 +13,11 @@ import org.springframework.transaction.annotation.Transactional;
 class TrialBalance {
 
     private final JdbcClient jdbcClient;
+    private final DailyClosing dailyClosing;
 
-    TrialBalance(JdbcClient jdbcClient) {
+    TrialBalance(JdbcClient jdbcClient, DailyClosing dailyClosing) {
         this.jdbcClient = jdbcClient;
+        this.dailyClosing = dailyClosing;
     }
 
     record Row(String ledgerAccount, BigDecimal debit, BigDecimal credit, BigDecimal balance) {}
@@ -63,6 +65,20 @@ class TrialBalance {
                 .list();
     }
 
+    // 마지막 마감 뒤 회계일만. 마감한 날은 마감 전에 검사했다. 그 뒤 덧붙은 줄은 전수 검사(findUnbalancedEntryIds)가 잡는다
+    // 마감일을 먼저 읽어 값으로 넘긴다. 같은 문장의 하위 쿼리로 두면 플래너가 범위를 몰라 원장 전체를 훑는 계획을 고른다
+    @Transactional(readOnly = true)
+    List<Long> findUnbalancedEntryIdsSinceLastClosing() {
+        return dailyClosing
+                .lastClosedDate()
+                .map(lastClosed -> jdbcClient
+                        .sql(UNBALANCED_ENTRIES.formatted("WHERE e.accounting_date > :date"))
+                        .param("date", lastClosed)
+                        .query(Long.class)
+                        .list())
+                .orElseGet(this::findUnbalancedEntryIds);
+    }
+
     // 회계일 하루치. 일 마감 전에 본다
     @Transactional(readOnly = true)
     List<Long> findUnbalancedEntryIds(LocalDate accountingDate) {
```

### `account-service/src/main/resources/application.yml`

**왜:** 전수 대사 시각, 대사 상한 두 개(매일 2분: 실행 계획이 틀어지면 드러나게 짧게, 전수 20분), 계정계 커넥션에 random_page_cost=1.1(기본 4는 HDD 기준이라 하루치만 읽으면 되는 마감·대사도 원장 전체를 훑었다: 하루치 검사 1.4s → 0.22s).

```diff
diff --git a/hyunsu/account-service/src/main/resources/application.yml b/hyunsu/account-service/src/main/resources/application.yml
index d73835d..fff2807 100644
--- a/hyunsu/account-service/src/main/resources/application.yml
+++ b/hyunsu/account-service/src/main/resources/application.yml
@@ -15,8 +15,9 @@ spring:
       # 함정: connection-init-sql 로 걸면 Hikari 가 커밋하지 않아 auto-commit: false 에서 롤백 때 SET 이 되돌아간다. 접속 파라미터로 건다
       # statement_timeout: 락이 아닌 이유로 멈춘 문장을 끊는다. 락 대기도 포함돼 lock_timeout 보다 길게 둔다(짧으면 409 대신 문장 초과)
       # idle_in_transaction_session_timeout: 트랜잭션을 연 채 쉬는 세션을 끊어 락을 푼다. 트랜잭션 상한(default-timeout) 이상으로 둔다
+      # random_page_cost: 기본(4)은 HDD 기준이라, 하루치 원장만 읽으면 되는 마감·대사에서도 원장 전체를 훑는 계획을 고른다(SSD 값 1.1)
       data-source-properties:
-        options: "-c lock_timeout=3s -c statement_timeout=5s -c idle_in_transaction_session_timeout=10s"
+        options: "-c lock_timeout=3s -c statement_timeout=5s -c idle_in_transaction_session_timeout=10s -c random_page_cost=1.1"
       # 풀이 바닥났을 때 커넥션을 기다리는 상한(ms). 기본 30초는 너무 길다
       connection-timeout: 3000
       # 커넥션 생존 확인 상한(ms). connection-timeout 보다 짧아야 한다(Hikari 가 검사하지 않는다)
@@ -90,6 +91,12 @@ pocketbank:
   reconciliation:
     # 원장 ↔ 잔액 대사 시각(한국 시간, 초 분 시 일 월 요일). "-" 면 끈다
     cron: "0 0 3 * * *"
+    # 원장 전체를 다시 읽는 전수 대사(마감한 날에 덧붙은 줄까지 본다). 매일 대사와 겹치지 않는 시각
+    full-cron: "0 0 4 * * SUN"
+    # 대사 트랜잭션의 문장·트랜잭션 상한(BatchReadTransaction). 잠금(lockAtMostFor 매일 30분·전수 1시간)보다 짧게 둔다
+    # 매일 대사는 하루치만 읽어 짧게 둔다. 실행 계획이 틀어져 원장 전체를 훑으면 넘어서 드러난다
+    timeout: 2m
+    full-timeout: 20m
   business-day:
     # 영업일 전환 주기(한국 시간). 자정 실행을 놓치거나 실패해도 10분 안에 따라잡는다
     # 이미 넘어갔으면 잠그지 않고 끝난다. 앱 시작 때도 한 번 돈다
```

### `account-service/src/main/java/com/pocketbank/account/domain/BatchReadTransaction.java` (새 파일)

**왜:** 대사만 문장·트랜잭션 상한을 늘린다(SET LOCAL). 요청 처리용 5초·10초는 그대로. 트랜잭션이 끝나면 풀려 커넥션을 돌려받은 요청은 원래 상한이다.

```diff
--- /dev/null	2026-12-15 10:48:26
+++ account-service/src/main/java/com/pocketbank/account/domain/BatchReadTransaction.java	2026-12-15 10:43:13
@@ -0,0 +1,37 @@
+package com.pocketbank.account.domain;
+
+import java.time.Duration;
+import java.util.function.Supplier;
+import org.springframework.jdbc.core.simple.JdbcClient;
+import org.springframework.stereotype.Component;
+import org.springframework.transaction.PlatformTransactionManager;
+import org.springframework.transaction.support.TransactionTemplate;
+
+// 대사용 읽기 트랜잭션. 커넥션 기본 상한(문장 5초·트랜잭션 10초)은 요청 처리 기준이라, 계좌·원장 수에 비례하는 대사는 데이터가 늘면 넘는다
+// 이 트랜잭션에서만 문장·트랜잭션 상한을 늘린다
+@Component
+class BatchReadTransaction {
+
+    private final PlatformTransactionManager transactionManager;
+    private final JdbcClient jdbcClient;
+
+    BatchReadTransaction(PlatformTransactionManager transactionManager, JdbcClient jdbcClient) {
+        this.transactionManager = transactionManager;
+        this.jdbcClient = jdbcClient;
+    }
+
+    <T> T run(Duration timeout, Supplier<T> work) {
+        TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
+        transactionTemplate.setReadOnly(true);
+        transactionTemplate.setTimeout(Math.toIntExact(timeout.toSeconds()));
+        return transactionTemplate.execute(status -> {
+            // 함정: 세 번째 인자 true(SET LOCAL)여야 트랜잭션이 끝날 때 풀린다. false 면 풀로 돌아간 커넥션에 남아 요청 처리 상한이 사라진다
+            jdbcClient
+                    .sql("SELECT set_config('statement_timeout', :ms, true)")
+                    .param("ms", String.valueOf(timeout.toMillis()))
+                    .query(String.class)
+                    .single();
+            return work.get();
+        });
+    }
+}
```

### `account-service/src/main/resources/db/migration/V32__index_journal_entries_accounting_date.sql` (새 파일)

**왜:** 일 마감·매일 대사가 회계일로 전표를 고른다. 없으면 하루치를 보려고 전표 1천만 건을 훑었다(1.1s → 0.07s). 운영 중 전표 INSERT 를 막지 않게 CONCURRENTLY.

```diff
--- /dev/null	2026-12-15 10:48:26
+++ account-service/src/main/resources/db/migration/V32__index_journal_entries_accounting_date.sql	2026-12-15 10:23:58
@@ -0,0 +1,3 @@
+-- 일 마감·매일 대사가 회계일로 전표를 고른다. 없으면 하루치를 보려고 쌓인 전표 전체를 훑는다
+-- 트랜잭션 밖에서 돈다(V32__…sql.conf). CONCURRENTLY 를 쓰는 이유와 실패 뒤 처리는 V31 과 같다
+CREATE INDEX CONCURRENTLY ix_journal_entries_accounting_date ON journal_entries (accounting_date);
```

### `account-service/src/main/resources/db/migration/V32__index_journal_entries_accounting_date.sql.conf` (새 파일)

**왜:** CONCURRENTLY 는 트랜잭션 밖에서만 돈다(V31 과 같은 방식).

```diff
--- /dev/null	2026-12-15 10:48:26
+++ account-service/src/main/resources/db/migration/V32__index_journal_entries_accounting_date.sql.conf	2026-12-15 10:23:58
@@ -0,0 +1 @@
+executeInTransaction=false
```

### `perf/seed-10m.sql`

**왜:** 최종 잔액은 맞았지만 하루 단위로 출금이 입금보다 먼저 와 잔액이 잠깐 음수인 계좌가 있었다(실제로 생길 수 없는 데이터). 일 마감의 CHECK 에 걸려 모든 계좌에 첫날 개설 입금을 넣었다.

```diff
diff --git a/hyunsu/perf/seed-10m.sql b/hyunsu/perf/seed-10m.sql
index d28aa11..84c0773 100644
--- a/hyunsu/perf/seed-10m.sql
+++ b/hyunsu/perf/seed-10m.sql
@@ -1,5 +1,5 @@
 -- 성능 측정용 1천만 전표 시드. 운영 DB 에서 돌리지 않는다(FK 검사를 끄고 인덱스를 지웠다 다시 만든다)
--- 계좌 10만 개, 전표 1천만 건(입금 40%·출금 30%·당행 이체 30%), 원장 줄 2천만 줄, 최근 365일
+-- 계좌 10만 개, 전표 1천만 건(+ 계좌마다 개설 입금 1건)(입금 40%·출금 30%·당행 이체 30%), 원장 줄 2천만 줄, 최근 365일
 -- 전표의 10%는 1번 계좌(법인 같은 거래 많은 계좌)를 건드린다. 나머지 계좌는 평균 약 180줄
 \timing on
 SET session_replication_role = replica;
@@ -49,8 +49,20 @@ UPDATE journal_lines l SET account_id = CASE WHEN l.account_id = 100000 THEN 2 E
  WHERE s.journal_entry_id = l.journal_entry_id AND s.side = 'DEBIT' AND l.side = 'CREDIT'
    AND l.account_id IS NOT NULL AND s.account_id = l.account_id;
 
-SELECT setval(pg_get_serial_sequence('journal_entries', 'id'), 10000000);
-SELECT setval(pg_get_serial_sequence('journal_lines', 'id'), 20000000);
+-- 개설 입금: 하루 단위로도 잔액이 음수가 되지 않게 모든 계좌에 첫날보다 하루 앞서 1천만 원을 넣는다
+INSERT INTO journal_entries (id, entry_type, posted_at, status, public_id, accounting_date)
+SELECT 10000000 + a, 'DEPOSIT', s.t - interval '1 day', 'POSTED', gen_random_uuid(), ((s.t - interval '1 day') AT TIME ZONE 'Asia/Seoul')::date
+  FROM generate_series(1, 100000) a, (SELECT MIN(posted_at) AS t FROM journal_entries WHERE id <= 10000000) s;
+INSERT INTO journal_lines (id, journal_entry_id, ledger_account, account_id, side, amount)
+SELECT 20000000 + a * 2 - 1 + k, 10000000 + a,
+       CASE k WHEN 0 THEN 'CASH' ELSE 'CUSTOMER_DEPOSIT' END,
+       CASE k WHEN 0 THEN NULL ELSE a END,
+       CASE k WHEN 0 THEN 'DEBIT' ELSE 'CREDIT' END,
+       10000000
+  FROM generate_series(1, 100000) a, generate_series(0, 1) k;
+
+SELECT setval(pg_get_serial_sequence('journal_entries', 'id'), 10100000);
+SELECT setval(pg_get_serial_sequence('journal_lines', 'id'), 20200000);
 SELECT setval(pg_get_serial_sequence('accounts', 'id'), 100000);
 
 DO $$ DECLARE r record; BEGIN
```

## 테스트

| 테스트 | 변경 |
|---|---|
| `ClosingDuringReconciliationTest` 마감일을_읽은_뒤_다음_날_마감이_끝나도_그날_원장을_두_번_더하지_않는다 | 추가(재현: 고치기 전 정상 계좌를 불일치로 보고 → 통과). 다른 세션이 마감을 커밋해야 해서 소유자 연결로 넣고 지운다 |
| `IncrementalReconciliationTest` 마감한_날은_마감_잔액으로_잇고_마감_뒤_원장을_더해_잔액과_비교한다 | 추가 |
| `IncrementalReconciliationTest` 마감한_날_사이에_거래가_없던_계좌도_며칠_전_마감_잔액에서_잇는다 | 추가 |
| `IncrementalReconciliationTest` 마감하지_않은_날의_불균형_전표는_매일_대사가_찾는다 | 추가 |
| `IncrementalReconciliationTest` 마감한_날_전표에_덧붙은_줄은_매일_대사가_못_보고_전수_대사가_잡는다 | 추가(사용자 결정의 범위를 테스트로 고정) |
| `BatchReadTransactionTest` 대사_트랜잭션_안에서만_문장_상한이_길고_커넥션을_돌려준_뒤에는_원래_상한이다 | 추가(같은 커넥션인지 pid 로 확인) |
| `ReconciliationJobTest` 매일_대사는_원장_전체를_다시_읽지_않는다 | 추가 |
| `ReconciliationJobTest` 매일_대사는_마지막_마감_뒤_불균형_전표_건수를_알리고… | 추가 |
| `ReconciliationJobTest` 전수_대사는_…(시산표·상쇄·잔액만 바뀐 계좌) 3개 | 기존 시산표 테스트 2개를 전수 대사로 옮기고 1개 추가 |
| `AccountCancelTest`·`AccountServiceTest`·`AccountDomainTestConfig` | 새 의존성(`DailyClosing`·`BatchReadTransaction`) 등록 |
| `src/test/resources/application.properties` | 전수 대사 cron 끔(일요일 04:00 테스트에 끼어들지 않게) |
| `ReconciliationJobTest` 불일치_id는_앞의_20개만_로그에_남기고_건수는_전부_알린다 | 추가(리뷰 반영) |
| `ReconciliationJobTest` 대사_상한이_잠금_시간_이상이면_앱이_뜨지_않는다 | 추가(리뷰 반영) |

## 검증

- `./gradlew check`: **종료 코드 0** (system-test 포함, 3분 16초)
- 재현: `ClosingDuringReconciliationTest` 실패(정상 계좌가 불일치 [1]) → 마감 잔액 상한 추가 → 통과
- 돌연변이 6개 모두 잡힘
  - 마감일 포함(`>=`) → `IncrementalReconciliationTest` 2개 실패
  - 가장 오래된 마감 잔액(`ORDER BY` 방향) → 실패
  - 마감 잔액 상한 제거 → `ClosingDuringReconciliationTest` 실패
  - `set_config(…, false)` → `BatchReadTransactionTest` 실패
  - 매일 대사가 전체 잔액 대사를 부름 → `ReconciliationJobTest` 실패
- 1천만 건 DB(`pb-perf`, 365일 마감 생성 후) 앱 계정·앱 커넥션 옵션으로:

| 작업 | 전 | 후 |
|---|---|---|
| 매일 대사 (불균형 / 잔액 / 보류), 캐시 있음 | 불균형 검사 **5초에 실패** | 0.06s / 1.75s / 0.07s |
| 매일 대사, 미마감이 하루 전체(9.3만 전표) | | 0.27s / 0.92s / 0.04s |
| 매일 대사, 완전 냉시작 | | 0.26s / 10.30s / 0.06s (상한 2분 안) |
| 전수 대사 (시산표 / 불균형 / 잔액), 냉시작 | 5초에 실패 | 10.5s / 14.4s / 5.2s (상한 20분 안) |
| 일 마감 하루치 불균형 검사 | 1.1s | 0.22s (인덱스 + random_page_cost 1.1) |
| 일 마감 하루(9.3만 전표) 세 INSERT | | 3.5s (트랜잭션 상한 10초 안) |

- 비판 에이전트 2개(정합성 / 운영·성능): MUST FIX 없음. 반영한 것 — 마감 잔액 상한(RR 의존 제거), 매일·전수 상한 분리, random_page_cost 를 앱 커넥션으로, 테스트 cron 끔, SET LOCAL 테스트에 pid 단언, 매일 대사 경로 테스트

## 전체 코드 리뷰 반영 (2026-12-15)

main 전체 리뷰(모듈별 에이전트 4개) 가운데 이 변경에 걸린 것만 여기서 고쳤다.

- 반영: 전수 대사에서 사라졌던 `trial balance ok total=` 로그, `ReconciliationJob` 의 `@Value` 두 개 → `ReconciliationProperties`(잠금 시간 검증), 불일치 id 로그 상한 20, `26-perf-1` 문서에 pgbench 스크립트가 앱 이체와 다른 점(영업일 `FOR SHARE`·멱등 INSERT 없음)
- 등급 조정: "전수 대사가 시산표 불일치를 알리지 않는다(MUST FIX)" — 알림은 빠지지 않는다. 원장 줄은 `journal_entry_id NOT NULL` + 외래 키라 반드시 전표에 속하고, 전표마다 차대가 맞으면 합계도 맞는다. 합계가 어긋나면 불균형 전표 알림이 함께 나간다. 사라진 정상 로그만 되살렸다
- 이 변경 밖이라 남김: 타행 송금 복구 작업이 업무 오류(409·일시 장애)를 Sentry "예상 못 한 오류"로 보냄, 정산 대사의 예상 못 한 오류가 WARNING 으로 묻힘, `HoldReconciliationJob`·`TraceIdFilter`·`DownstreamClients` 의 `@Value`, `SchedulerLockConfig` 주석. 리팩터링 제안(`Won` 값 객체, 멱등 흐름 합치기 등)은 동작 문제가 없어 하지 않는다

## 검토 결과

- **DEFER**: 매일 잔액 대사는 **계좌 수**에 비례한다. 계좌마다 마지막 마감 잔액을 인덱스로 찾아 10만 계좌에서 캐시 있으면 0.9~1.8초, 냉시작 10초. 원장 크기와는 무관하다. 계좌 1천만 개면 분 단위가 되므로 그때는 "마감 뒤 거래가 있던 계좌 + 잔액이 바뀐 계좌"만 보거나 계좌별 최신 마감 잔액 표를 두는 방식으로 바꾼다
- **DEFER**: 마감이 불균형으로 막히면 마지막 마감일이 멈춰 매일 대사가 읽는 범위가 날마다 늘어난다(정합성은 맞다). 같은 불균형 전표가 "마감 막힘"과 "불균형 전표" 두 알림으로 온다
- **DEFER**: 스케줄 작업 예외(전수 대사가 20분을 넘는 경우 등)는 Spring 기본 로그(ERROR)만 남는다. Sentry 가 ERROR 로그를 이벤트로 올리는지는 확인 안 함 — 관측성 단계에서 본다
- **ALTERNATIVE**: 회계일을 DB 가 강제하지 않아(트리거를 두지 않기로 결정) 버그·수동 SQL 로 마감한 날에 **전표째** 소급되면, 잔액도 함께 바뀐 경우 매일 대사가 계속 불일치를 알린다(마감 행은 고칠 수 없다). 전수 대사에 "마감 잔액 + 마감 뒤 원장 = 원장 전체" 검사를 더하는 방법이 있다. 지금 앱 경로로는 생기지 않는다
- **ALTERNATIVE**: 전수 대사는 읽기 복제본에서 돌리면 운영 DB 부하(측정: 대사 중 TPS 23% 하락)를 없앤다. 지금은 DB 하나
- **KEEP**: 시산표 합계(`compute`)는 전표별 검사가 모두 맞으면 저절로 맞아 겹치는 검사지만, 은행 표준 보고 값이라 전수 대사에 남겼다
- **KEEP**: 영업일 전환이 테이블 잠금으로 거래와 줄을 서고 커밋된 뒤 마감이 돌아, 마감한 날에 앱 경로로 줄이 더 들어오지 않는다(`BusinessCalendar`·`BusinessDaySwitchJob`). 증분 대사의 전제다

## 바뀐 파일

- 운영: 위 diff 의 파일, `perf/seed-10m.sql`
- 테스트: 위 표의 파일
- 이 문서, `ROADMAP.md`

## 남은 작업

- 매일 잔액 대사의 계좌 수 비례(DEFER, 계좌 수가 늘 때)
- 관측성(LGTM + Sentry) → API 전체 경로 P95·P99, 커넥션 풀·CPU 포화(k6)
