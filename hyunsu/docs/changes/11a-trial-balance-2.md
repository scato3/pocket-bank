# 레슨 11a · ② 대사 작업에 시산표 검사 연결

- 범위: 매일 03:00(KST) 대사 작업이 시산표 → 계좌 대사 순으로 돌고, 원장 차대가 어긋나면 알린다
- 상태: 커밋 전
- 사용자 결정(①에서 정함): 기존 `ReconciliationJob`에 붙여 스케줄·공통 오류 처리기(`SchedulingConfig`) 재사용, Sentry에는 불균형 전표 건수만·로그에는 전표 id 목록, 불균형 전표 조회는 전체 합계와 상관없이, 별도 스케줄러·API·마이그레이션·자동 복구 없음

---

## 무엇을 막나

| 상황 | 없을 때 | 지금 |
|---|---|---|
| 트리거를 우회해 차대가 틀린 전표가 들어옴 | 시산표 쿼리를 부르는 곳이 테스트뿐이라 아무도 모른다 | 03:00에 ERROR 로그 `trial balance mismatch totalDebit=… totalCredit=… unbalancedEntryCount=N entryIds=[…]` + Sentry `journal entries unbalanced`(건수 태그, 고정 fingerprint) |
| 두 전표의 오류가 서로 상쇄됨 | 전체 합계만 보면 맞아 보인다 | 전표별 검사가 찾아 같은 알림 |
| 시산표 쿼리가 예외 | — | 공통 오류 처리기가 ERROR 로그 + Sentry. 그날 계좌 대사는 건너뛴다(아래 KEEP) |

## 운영 코드 diff

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/ReconciliationJob.java b/hyunsu/src/main/java/com/pocketbank/account/domain/ReconciliationJob.java
index 61b7ad6..11b0a37 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/ReconciliationJob.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/ReconciliationJob.java
@@ -7,23 +7,47 @@ import org.slf4j.LoggerFactory;
 import org.springframework.scheduling.annotation.Scheduled;
 import org.springframework.stereotype.Component;
 
-// 원장과 계좌 잔액을 하루 한 번 맞춰 보고, 어긋난 계좌가 있으면 알린다
+// 하루 한 번 시산표와 계좌 대사를 돌려, 원장 차대가 맞지 않거나 계좌 잔액이 원장과 어긋나면 알린다
 @Component
 class ReconciliationJob {
 
     private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);
 
+    private final TrialBalance trialBalance;
     private final LedgerReconciliation ledgerReconciliation;
     private final ErrorReporter errorReporter;
 
-    ReconciliationJob(LedgerReconciliation ledgerReconciliation, ErrorReporter errorReporter) {
+    ReconciliationJob(
+            TrialBalance trialBalance, LedgerReconciliation ledgerReconciliation, ErrorReporter errorReporter) {
+        this.trialBalance = trialBalance;
         this.ledgerReconciliation = ledgerReconciliation;
         this.errorReporter = errorReporter;
     }
 
-    // 대사 쿼리는 한 문장이라 한 시점의 스냅샷을 읽는다. 도는 중에 들어온 거래 때문에 거짓 경보가 나지 않는다
+    // 쿼리마다 한 문장이라 한 시점의 스냅샷을 읽는다. 도는 중에 들어온 거래 때문에 거짓 경보가 나지 않는다
     @Scheduled(cron = "${pocketbank.reconciliation.cron}", zone = "Asia/Seoul")
     void run() {
+        checkTrialBalance();
+        reconcileAccounts();
+    }
+
+    private void checkTrialBalance() {
+        TrialBalance.Sheet sheet = trialBalance.compute();
+        List<Long> entryIds = trialBalance.findUnbalancedEntryIds();
+        if (sheet.balanced() && entryIds.isEmpty()) {
+            log.info("trial balance ok total={}", sheet.totalDebit());
+            return;
+        }
+        log.error(
+                "trial balance mismatch totalDebit={} totalCredit={} unbalancedEntryCount={} entryIds={}",
+                sheet.totalDebit(),
+                sheet.totalCredit(),
+                entryIds.size(),
+                entryIds);
+        errorReporter.reportUnbalancedJournalEntries(entryIds.size());
+    }
+
+    private void reconcileAccounts() {
         List<Long> accountIds = ledgerReconciliation.findMismatchedAccountIds();
         if (accountIds.isEmpty()) {
             log.info("ledger reconciliation ok");
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
index 61a3c0a..f078bcf 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
@@ -40,4 +40,12 @@ public class ErrorReporter {
             scope.setFingerprint(List.of("ledger-balance-mismatch"));
         });
     }
+
+    // 어느 전표인지는 로그에 전표 id 로 남긴다
+    public void reportUnbalancedJournalEntries(int count) {
+        scopes.captureMessage("journal entries unbalanced", SentryLevel.ERROR, scope -> {
+            scope.setTag("unbalancedCount", String.valueOf(count));
+            scope.setFingerprint(List.of("journal-entry-unbalanced"));
+        });
+    }
 }
```

- `checkTrialBalance`: 전체가 맞고(`balanced()`) 불균형 전표가 없을 때만 ok. 둘 중 하나라도 어긋나면 알린다
- `sheet.balanced()` 조건을 남긴 이유: 외래 키가 있으면 "전체가 어긋나면 어긋난 전표가 반드시 있다". 하지만 이 점검이 잡으려는 트리거 우회(`session_replication_role = replica`)는 외래 키 검사도 끈다. 없는 전표를 가리키는 줄이 생기면 전표별 검사에는 안 걸리고 전체 합계만 어긋난다
- `reportUnbalancedJournalEntries`: `reportLedgerMismatch`와 같은 모양(ERROR, 건수 태그, 고정 fingerprint)이고 fingerprint만 다르다. 두 문제는 원인과 대응이 달라 다른 이슈로 쌓는다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `ReconciliationJobTest` | 생성자에 `TrialBalance` 추가. 시산표 불일치(가짜 `TrialBalance`) → `reportUnbalancedJournalEntries(2)`, 로그에 합계·건수·전표 id, 이어서 계좌 대사도 돈다. 전체 합계가 맞아도 불균형 전표가 있으면 알린다. 정상이면 두 알림 모두 없음 |
| `SentryReportingTest` | 불균형 전표 이벤트: ERROR, `journal entries unbalanced`, `unbalancedCount` 태그, fingerprint `journal-entry-unbalanced` |

작업 테스트에서 시산표를 가짜 객체로 둔 이유: 불균형 전표는 트리거가 막아 정상 경로로 만들 수 없다. 쿼리 자체는 ①의 `TrialBalanceTest`가 소유자 세션에서 트리거를 우회해 검증한다.

## 재현 → 수정

| 테스트 | 수정 전 | 수정 후 |
|---|---|---|
| `ReconciliationJobTest`, `SentryReportingTest` 새 테스트 | 생성자·메서드가 없어 컴파일 실패 | 통과 |
| 변이: 조건을 `sheet.balanced()`만으로 | — | 1개 실패(상쇄 전표) |

## 검증

- `./gradlew check` 종료 코드 0, 테스트 478개 통과
- 서브 에이전트 리뷰(읽기 전용)
  - MUST FIX: 없음
  - SHOULD IMPROVE(반영)
    - "원장이 틀리면 계좌 대사를 믿을 수 없어 시산표를 먼저 본다" 주석은 코드가 그렇게 동작하지 않아(대사를 막지 않는다) 오해를 부른다 → 지웠다. 순서를 고른 이유는 이 문서에 둔다
    - 시산표 불일치 뒤에도 계좌 대사가 이어서 도는지 단언이 없었다 → `ledger reconciliation ok` 로그 단언 추가
  - ALTERNATIVE
    - `sheet.balanced() &&` 조건은 외래 키가 있으면 도달 못 하는 경로라 지울 수 있다 → 유지. 트리거 우회가 외래 키도 꺼서 실제로 도달한다(위 설명)
    - 태그 이름을 `count`로 통일 → fingerprint가 달라 이슈는 어차피 나뉜다. 유지
  - DEFER: 로그의 id 목록 상한(계좌 대사와 함께 "앞 N건 + 총건수"로), 작업이 아예 안 돈 날 감지(Sentry Crons)
  - KEEP: 시산표 쿼리가 예외면 그날 계좌 대사를 건너뛴다. 예외는 공통 오류 처리기가 Sentry로 보내 조용히 묻히지 않고, 둘 다 같은 DB를 읽어 DB 장애면 계좌 대사도 실패한다. 단계마다 try/catch로 이어 가면 예외를 삼킬 위험이 생긴다. 단계가 늘거나 서로 독립적으로 돌아야 할 때 `@Scheduled` 메서드를 나눈다
- 코드 파일 4개(운영 2, 테스트 2)로 지침(2~3개)보다 하나 많다. `SentryReportingTest` 변경은 이벤트 모양 테스트 하나다

## 바뀐 파일

- `src/main/java/com/pocketbank/account/domain/ReconciliationJob.java`
- `src/main/java/com/pocketbank/shared/ErrorReporter.java`
- `src/test/java/com/pocketbank/account/domain/ReconciliationJobTest.java`
- `src/test/java/com/pocketbank/shared/SentryReportingTest.java`
- `docs/changes/11a-trial-balance-2.md`, `docs/changes/11a-trial-balance.md`, `ROADMAP.md`

## 남은 작업

- 테스트 정리: 트리거 우회 헬퍼를 `TestAccounts`로 합치기(①에서 미룸)
- 다음 레슨 11b 영업일과 휴일
