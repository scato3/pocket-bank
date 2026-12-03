# 레슨 11 · ② 대사 작업과 알림

- 범위: 매일 03:00(KST)에 대사를 돌려 불일치가 있으면 알린다. 예약 작업이 예외로 실패해도 알린다
- 상태: 커밋 전
- 사용자 결정
  - 실행 `@Scheduled` 단독, 알림은 Sentry에 건수만·로그에 내부 id 목록, 하루 1번 새벽(①에서 결정)
  - 예약 작업 실패 알림: 스케줄러 오류 처리기 하나로(작업 안 try/catch, Sentry Crons와 비교해 고름)
  - 대사 쿼리 시간 상한(문장 5초)은 지금은 둔다. 넘기면 실패 알림으로 드러난다

---

## 무엇을 막나

| 상황 | 없을 때 | 지금 |
|---|---|---|
| 누군가 원장 없이 잔액만 바꿈(운영 SQL 실수, 버그) | 탐지 쿼리를 부르는 곳이 테스트뿐이라 아무도 모른다 | 다음 날 03:00 대사가 찾아 Sentry에 `ledger balance mismatch`(건수 태그), 로그에 `accountIds=[…]` |
| 대사 쿼리가 실패(시간 초과 등) | Spring 기본 처리기(`TaskUtils$LoggingErrorHandler`)가 로그만 남기고 삼킨다. 대사가 조용히 빠진다 | 오류 처리기가 ERROR 로그 + Sentry |

## 운영 코드 diff

`ReconciliationJob`·`SchedulingConfig`는 새 파일이다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
index 4280b24..61a3c0a 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
@@ -2,6 +2,8 @@ package com.pocketbank.shared;
 
 import io.sentry.IScopes;
 import io.sentry.ScopesAdapter;
+import io.sentry.SentryLevel;
+import java.util.List;
 import org.springframework.stereotype.Component;
 
 // 오류 추적 서비스(Sentry)로 보내는 창구
@@ -25,4 +27,17 @@ public class ErrorReporter {
     public void reportHttpUnexpected(Throwable error, String traceId) {
         scopes.captureException(error, scope -> scope.setTag(TRACE_ID_TAG, traceId));
     }
+
+    // 요청 밖(예약 작업 등)
+    public void reportUnexpected(Throwable error) {
+        scopes.captureException(error);
+    }
+
+    // 건수만 보낸다(어느 계좌인지는 로그에 내부 id 로). fingerprint 를 고정해 날마다 같은 이슈에 쌓는다
+    public void reportLedgerMismatch(int count) {
+        scopes.captureMessage("ledger balance mismatch", SentryLevel.ERROR, scope -> {
+            scope.setTag("mismatchCount", String.valueOf(count));
+            scope.setFingerprint(List.of("ledger-balance-mismatch"));
+        });
+    }
 }
diff --git a/hyunsu/src/main/resources/application.yml b/hyunsu/src/main/resources/application.yml
index cdb01b1..22e2e63 100644
--- a/hyunsu/src/main/resources/application.yml
+++ b/hyunsu/src/main/resources/application.yml
@@ -50,7 +50,7 @@ logging:
     # 로그 줄마다 요청의 추적 ID(TraceIdFilter)를 찍는다
     correlation: "[%X{traceId:-}] "
 
-# HTTP 5xx 는 ErrorReporter 가, 요청 밖 예외는 SDK 가 보낸다. 둘 다 SentryEventScrubber 를 거친다
+# HTTP 5xx·예약 작업 예외·대사 불일치는 ErrorReporter 가, 그 밖의 요청 밖 예외는 SDK 가 보낸다. 모두 SentryEventScrubber 를 거친다
 sentry:
   # 비어 있으면 SDK 가 꺼져 아무것도 보내지 않는다
   dsn: ${SENTRY_DSN:}
@@ -68,3 +68,6 @@ pocketbank:
   cursor:
     # 거래 내역 커서 암호화 키(Base64, 32바이트). 환경변수로만 준다
     key: ${POCKETBANK_CURSOR_KEY:}
+  reconciliation:
+    # 원장 ↔ 잔액 대사 시각(한국 시간, 초 분 시 일 월 요일). "-" 면 끈다
+    cron: "0 0 3 * * *"
diff --git a/src/main/java/com/pocketbank/account/domain/ReconciliationJob.java b/src/main/java/com/pocketbank/account/domain/ReconciliationJob.java
new file mode 100644
index 0000000..61b7ad6
--- /dev/null
+++ b/src/main/java/com/pocketbank/account/domain/ReconciliationJob.java
@@ -0,0 +1,35 @@
+package com.pocketbank.account.domain;
+
+import com.pocketbank.shared.ErrorReporter;
+import java.util.List;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.scheduling.annotation.Scheduled;
+import org.springframework.stereotype.Component;
+
+// 원장과 계좌 잔액을 하루 한 번 맞춰 보고, 어긋난 계좌가 있으면 알린다
+@Component
+class ReconciliationJob {
+
+    private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);
+
+    private final LedgerReconciliation ledgerReconciliation;
+    private final ErrorReporter errorReporter;
+
+    ReconciliationJob(LedgerReconciliation ledgerReconciliation, ErrorReporter errorReporter) {
+        this.ledgerReconciliation = ledgerReconciliation;
+        this.errorReporter = errorReporter;
+    }
+
+    // 대사 쿼리는 한 문장이라 한 시점의 스냅샷을 읽는다. 도는 중에 들어온 거래 때문에 거짓 경보가 나지 않는다
+    @Scheduled(cron = "${pocketbank.reconciliation.cron}", zone = "Asia/Seoul")
+    void run() {
+        List<Long> accountIds = ledgerReconciliation.findMismatchedAccountIds();
+        if (accountIds.isEmpty()) {
+            log.info("ledger reconciliation ok");
+            return;
+        }
+        log.error("ledger balance mismatch count={} accountIds={}", accountIds.size(), accountIds);
+        errorReporter.reportLedgerMismatch(accountIds.size());
+    }
+}
diff --git a/src/main/java/com/pocketbank/shared/SchedulingConfig.java b/src/main/java/com/pocketbank/shared/SchedulingConfig.java
new file mode 100644
index 0000000..9531f95
--- /dev/null
+++ b/src/main/java/com/pocketbank/shared/SchedulingConfig.java
@@ -0,0 +1,25 @@
+package com.pocketbank.shared;
+
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.boot.task.ThreadPoolTaskSchedulerCustomizer;
+import org.springframework.context.annotation.Bean;
+import org.springframework.context.annotation.Configuration;
+import org.springframework.scheduling.annotation.EnableScheduling;
+
+// 예약 작업(대사 등)을 켠다
+@Configuration(proxyBeanMethods = false)
+@EnableScheduling
+class SchedulingConfig {
+
+    private static final Logger log = LoggerFactory.getLogger(SchedulingConfig.class);
+
+    // 함정: 기본 처리기는 예약 작업의 예외를 로그만 남기고 삼킨다. 그대로 두면 대사가 실패해도 아무도 모른다
+    @Bean
+    ThreadPoolTaskSchedulerCustomizer reportScheduledTaskFailures(ErrorReporter errorReporter) {
+        return scheduler -> scheduler.setErrorHandler(error -> {
+            log.error("scheduled task failed", error);
+            errorReporter.reportUnexpected(error);
+        });
+    }
+}
```

- `ErrorReporter.reportLedgerMismatch`: fingerprint를 고정해 날마다 새 이슈가 아니라 한 이슈에 쌓인다. 계좌 정보는 싣지 않는다
- `SchedulingConfig`: `@EnableScheduling`을 메인 클래스 대신 여기 둬 오류 처리기와 한곳에 모았다. 처리기는 예외를 다시 던지지 않아 cron 작업은 다음 회차에도 돈다(`ReschedulingRunnable`)
- `sentry-logback`이 없어 `log.error`만으로는 Sentry에 가지 않는다. 그래서 로그와 `ErrorReporter`를 둘 다 부르고, 두 번 가지도 않는다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `ReconciliationJobTest`(새 파일) | 잔액만 바꾼 계좌 → `reportLedgerMismatch(1)`, 로그에 `count=1 accountIds=[id]`, 계좌번호 없음. 맞으면 알리지 않음 |
| `SentryReportingTest` | 대사 불일치 이벤트(ERROR·건수 태그·고정 fingerprint), 예약 작업 예외 이벤트(입력값·request 없음) 2개 추가 |
| `src/test/resources/application.properties` | `pocketbank.reconciliation.cron=-`. 테스트가 03:00 KST에 돌면 실제 대사가 끼어든다 |

## 재현 → 수정

| 테스트 | 수정 전 | 수정 후 |
|---|---|---|
| `ReconciliationJobTest`, 대사 불일치 Sentry 테스트 | 작업·메서드가 없어 컴파일 실패 | 통과 |
| `예약_작업이_던진_예외도_입력값_없이_간다` | `ConditionTimeoutException`(5초 안에 이벤트 없음). 로그에는 `TaskUtils$LoggingErrorHandler : Unexpected error occurred in scheduled task` | 통과 |

## 검증

- `./gradlew check`: 종료 코드 0, 테스트 471개 통과(467 + 4)
- 서브 에이전트 검증 1차
  - **MUST FIX**: 예약 작업 예외가 기본 처리기에 삼켜져 Sentry에 안 간다 → 사용자 결정으로 오류 처리기, **반영**
  - **SHOULD IMPROVE**: 로그 단언 `contains(id)`가 약하다(작은 수는 시각·PID에도 있다) → `count=1 accountIds=[id]`, `verify(...(1))`로 좁힘. `@EnableScheduling`을 별도 설정으로 → **반영**. 문장 상한 5초와 전체 스캔 → 사용자 결정으로 보류
  - **ALTERNATIVE**: Sentry Crons `@SentryCheckIn`
  - **DEFER**: ShedLock(여러 대), 증분 대사, 테스트 중 cron 끄기 → cron 끄기는 한 줄이라 **반영**
  - **KEEP**: 스냅샷 주석(READ COMMITTED에서도 한 문장은 시작 시점 스냅샷), `captureMessage`+콜백(이번 캡처에만 태그), scrubber가 요청 밖 메시지는 그대로 통과, 맞으면 알리지 않는 테스트, ok INFO 로그
- 서브 에이전트 검증 2차(수정분)
  - **MUST FIX**: 없음. cron 경로도 같은 처리기를 쓴다(`ScheduledTaskRegistrar` → `ThreadPoolTaskScheduler.schedule(Runnable, Trigger)` → `ReschedulingRunnable`), `.properties`가 `.yml`을 덮고 `-`는 작업 등록 자체를 안 한다
  - **SHOULD IMPROVE**: `reportUnexpected` 주석이 메서드 이름을 다시 적음 → **반영**
  - **DEFER**: 앱이 03:00에 내려가 대사가 아예 안 돈 경우는 처리기로 못 잡는다(Sentry Crons). `setErrorHandler`는 `submit()`에도 걸려 `Future`가 정상 완료로 보인다. 지금 `submit()` 쓰는 곳은 없다

## 바뀐 파일

- 운영: `ReconciliationJob.java`(새), `SchedulingConfig.java`(새), `ErrorReporter.java`, `application.yml`
- 테스트: `ReconciliationJobTest.java`(새), `SentryReportingTest.java`, `src/test/resources/application.properties`
- 문서: `ROADMAP.md`, `docs/changes/11-reconciliation-2.md`(새), `docs/changes/11-reconciliation.md`(레슨 정리, 새)

## 남은 작업

- 레슨 11a 계정별 원장과 시산표
