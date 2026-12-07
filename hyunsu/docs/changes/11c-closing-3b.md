# 레슨 11c · ③-b 영업일 전환 작업에 마감 연결

- 범위: 전환 작업이 전환을 커밋한 뒤 밀린 날을 날짜 순서대로 마감한다. 차대가 안 맞는 날에서 멈추고 알린다. 앱 시작 때도 따라잡는다
- 상태: 푸시
- 사용자 결정
  - 전환이 커밋된 뒤 마감한다(③ 결정)
  - 예약 실행(10분마다)은 매번 마감을 시도한다. 막힌 날 알림(ERROR + Sentry)은 영업일이 바뀐 실행과 앱 시작 때만 보낸다(하루 144번 알리지 않는다)
  - 앱 시작 때 마감이 예상 못 한 오류로 실패해도 앱은 뜬다(ERROR + Sentry). 전환 실패는 지금처럼 앱을 세운다

---

## 흐름

| 실행 | 전환 | 마감 | 막힌 날 알림 |
|---|---|---|---|
| 예약(10분마다) | 오늘 이후 첫 영업일로 | 마감할 날짜마다: 불균형 전표 확인 → 마감 | 영업일이 바뀐 실행만 |
| 앱 시작 | 같음. 실패하면 앱이 뜨지 않는다 | 같음. 예상 못 한 오류는 잡아서 ERROR + Sentry, 앱은 뜬다 | 항상 |

- 전환과 마감은 각자 트랜잭션이다. 전환 트랜잭션을 작업에서 `BusinessCalendar.advanceTo()`로 옮겼다. 전환이 커밋돼야 지난 날 전표를 쓰던 거래가 모두 끝난다(전환의 테이블 잠금이 그 거래들을 기다린다)
- 휴일 누락 확인은 이제 전환 커밋 뒤에 돈다. 전에는 테이블 잠금 안에서 돌았다
- 차대가 안 맞는 날에서 멈춘다. 그 뒤 날은 전일 잔액(그날 마감)이 없어서다. 고치면 다음 실행(10분 안)이 그날부터 마감한다

## 운영 코드 diff

```diff
# account/domain/BusinessDaySwitchJob.java
@@ -4,44 +4,93 @@ import com.pocketbank.shared.ErrorReporter;
 import java.time.Clock;
 import java.time.LocalDate;
 import java.time.Month;
+import java.util.List;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
 import org.springframework.boot.context.event.ApplicationReadyEvent;
 import org.springframework.context.event.EventListener;
 import org.springframework.scheduling.annotation.Scheduled;
 import org.springframework.stereotype.Component;
-import org.springframework.transaction.annotation.Transactional;
 
-// 영업일 전환: 오늘(KST) 이후 첫 영업일로 현재 영업일을 옮긴다. 휴일 자정에는 다음 영업일로 넘어간다
+// 영업일 전환: 오늘(KST) 이후 첫 영업일로 현재 영업일을 옮기고, 넘어갔으면 지난 영업일을 마감한다
+// 휴일 자정에는 다음 영업일로 넘어간다
+// 함정: 전환과 마감은 각자 트랜잭션이다. 전환이 커밋돼야 지난 날 전표를 쓰던 거래가 모두 끝나 마감이 그날을 다 본다
 @Component
 class BusinessDaySwitchJob {
 
     private static final Logger log = LoggerFactory.getLogger(BusinessDaySwitchJob.class);
 
     private final BusinessCalendar businessCalendar;
+    private final DailyClosing dailyClosing;
+    private final TrialBalance trialBalance;
     private final ErrorReporter errorReporter;
     private final Clock clock;
 
-    BusinessDaySwitchJob(BusinessCalendar businessCalendar, ErrorReporter errorReporter, Clock clock) {
+    BusinessDaySwitchJob(
+            BusinessCalendar businessCalendar,
+            DailyClosing dailyClosing,
+            TrialBalance trialBalance,
+            ErrorReporter errorReporter,
+            Clock clock) {
         this.businessCalendar = businessCalendar;
+        this.dailyClosing = dailyClosing;
+        this.trialBalance = trialBalance;
         this.errorReporter = errorReporter;
         this.clock = clock;
     }
 
-    // 앱 시작 때도 돈다. 자정에 앱이 내려가 있었으면 전날 영업일에 머물러 그 사이 거래가 전날 장부에 들어간다
-    // 시작 때 실패하면 앱이 뜨지 않는다. 영업일이 틀린 채 거래를 받는 것보다 낫다
-    // 함정: 이 트랜잭션에서 계좌 등 다른 행을 잠그지 않는다. 거래는 계좌 → 영업일 순서로 잠가 데드락이 난다
+    // 마감은 매번 시도해 일시 오류나 고친 불일치를 10분 안에 따라잡는다. 막힌 날 알림은 넘어간 실행에서만 보낸다
     @Scheduled(cron = "${pocketbank.business-day.switch-cron}", zone = "Asia/Seoul")
-    @EventListener(ApplicationReadyEvent.class)
-    @Transactional
     void switchBusinessDay() {
+        boolean switched = switchToToday();
+        closePendingDays(switched);
+    }
+
+    // 자정에 앱이 내려가 있었으면 전날 영업일에 머물러 그 사이 거래가 전날 장부에 들어간다. 마감도 밀려 있을 수 있다
+    // 전환이 실패하면 앱이 뜨지 않는다. 영업일이 틀린 채 거래를 받는 것보다 낫다
+    // 마감이 실패해도 앱은 뜬다. 영업일은 이미 맞고, 사후 집계 때문에 거래를 멈추지 않는다. 10분 뒤 다시 시도한다
+    @EventListener(ApplicationReadyEvent.class)
+    void switchAndCatchUpOnStartup() {
+        switchToToday();
+        try {
+            closePendingDays(true);
+        } catch (RuntimeException e) {
+            log.error("daily closing failed on startup", e);
+            errorReporter.reportUnexpected(e);
+        }
+    }
+
+    private boolean switchToToday() {
         LocalDate today = LocalDate.ofInstant(clock.instant(), DailyTransferLimit.BANK_ZONE);
         LocalDate target = businessCalendar.firstBusinessDayOnOrAfter(today);
-        if (businessCalendar.advanceTo(target)) {
-            log.info("business day switched to {}", target);
-            warnIfNextYearHolidaysMissing(today);
-        } else {
+        if (!businessCalendar.advanceTo(target)) {
             log.debug("business day unchanged (target {})", target);
+            return false;
+        }
+        log.info("business day switched to {}", target);
+        warnIfNextYearHolidaysMissing(today);
+        return true;
+    }
+
+    // 날짜 순서대로 하루씩 마감한다. 차대가 안 맞는 날에서 멈춘다. 그 뒤 날은 전일 잔액(그날 마감)이 없다
+    private void closePendingDays(boolean alertIfBlocked) {
+        for (LocalDate date : dailyClosing.findDatesToClose()) {
+            List<Long> entryIds = trialBalance.findUnbalancedEntryIds(date);
+            if (!entryIds.isEmpty()) {
+                if (!alertIfBlocked) {
+                    log.debug("daily closing still blocked businessDate={}", date);
+                    return;
+                }
+                log.error(
+                        "daily closing blocked businessDate={} unbalancedEntryCount={} entryIds={}",
+                        date,
+                        entryIds.size(),
+                        entryIds);
+                errorReporter.reportClosingBlocked(date, entryIds.size());
+                return;
+            }
+            dailyClosing.close(date);
+            log.info("daily closed businessDate={}", date);
         }
     }
 
# account/domain/BusinessCalendar.java
@@ -3,6 +3,7 @@ package com.pocketbank.account.domain;
 import java.time.LocalDate;
 import org.springframework.jdbc.core.simple.JdbcClient;
 import org.springframework.stereotype.Component;
+import org.springframework.transaction.annotation.Transactional;
 
 // 은행 영업일(business_day)과 휴일(holidays)
 // SQL 인 이유: 둘 다 엔티티가 없는 설정성 테이블이다
@@ -40,6 +41,8 @@ class BusinessCalendar {
     // 함정: 행 UPDATE 만 하면 공유 잠금(FOR SHARE)이 끊이지 않을 때 끝내 잠금을 못 얻는다. 새 공유 잠금이 기다리는 UPDATE 를
     // 건너뛰어 합류하기 때문이다. 테이블 잠금은 순서대로 줄을 서 새 거래가 전환 뒤에 선다
     // 이미 넘어갔으면 잠그지 않고 끝낸다. 테이블 잠금 동안 새 거래가 줄을 서므로 바꿀 때만 잡는다
+    // 함정: 이 트랜잭션에서 계좌 등 다른 행을 잠그지 않는다. 거래는 계좌 → 영업일 순서로 잠가 데드락이 난다
+    @Transactional
     boolean advanceTo(LocalDate target) {
         LocalDate current = jdbcClient
                 .sql("SELECT business_date FROM business_day")
# account/domain/DailyClosing.java
@@ -10,7 +10,7 @@ import org.springframework.transaction.annotation.Transactional;
 
 // 일 마감: 지난 회계일 하루의 계정과목별 일계와 계좌별 마감 잔액을 남긴다
 // SQL 인 이유: 마감 테이블·계정과목표는 엔티티가 없고, 전날 마감 + 그날 원장 집계를 INSERT … SELECT 한 문장으로 넣는다
-// 함정: 날짜 순서대로, 영업일 전환이 커밋된 뒤에만 마감한다. 앞날이 비면 전일 잔액이 틀리고, 전환 전이면 그날 전표가 더 들어온다
+// 함정: 날짜 순서대로 마감한다. 앞날이 비면 전일 잔액이 틀린다
 @Component
 class DailyClosing {
 
# shared/ErrorReporter.java
@@ -3,6 +3,7 @@ package com.pocketbank.shared;
 import io.sentry.IScopes;
 import io.sentry.ScopesAdapter;
 import io.sentry.SentryLevel;
+import java.time.LocalDate;
 import java.util.List;
 import org.springframework.stereotype.Component;
 
@@ -49,6 +50,15 @@ public class ErrorReporter {
         });
     }
 
+    // 차대가 안 맞는 전표 때문에 그날부터 마감하지 못했다. 어느 전표인지는 로그에 전표 id 로 남긴다
+    public void reportClosingBlocked(LocalDate businessDate, int unbalancedCount) {
+        scopes.captureMessage("daily closing blocked", SentryLevel.ERROR, scope -> {
+            scope.setTag("businessDate", businessDate.toString());
+            scope.setTag("unbalancedCount", String.valueOf(unbalancedCount));
+            scope.setFingerprint(List.of("daily-closing-blocked"));
+        });
+    }
+
     // 다음 해 휴일 마이그레이션 누락. 돈이 틀어지진 않지만 휴일 거래의 회계일이 어긋나 WARNING 으로 보낸다
     public void reportMissingHolidays(int year) {
         scopes.captureMessage("holidays missing for next year", SentryLevel.WARNING, scope -> {
```

- `DailyClosing` 주석: "전환이 커밋된 뒤에만 마감한다"는 순서를 실제로 지키는 작업 쪽에만 둔다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `BusinessDaySwitchJobTest` | 전환만 보는 기존 테스트는 마감을 가짜로(진짜면 다른 테스트의 회계일부터 2099년까지 매일 마감). 새 테스트(1990년): 영업일이 바뀌면 지난 날 마감, 그대로여도 밀린 날 마감, 그대로면 막힌 날을 다시 알리지 않음, 앱 시작 때 밀린 날 마감, 불균형 날에서 멈추고 알림(그 뒤 날은 차대가 맞아도 마감하지 않음), 앱 시작 때 마감이 실패해도 전환은 남고 알림 |
| `BusinessDaySwitchJobCommitTest` | 전환과 마감이 각자 커밋되는지 본다. 마지막 마감을 2주 전으로 넣어 두고 끝나면 소유자 세션으로 지운다(남으면 다른 테스트의 마감할 날짜가 바뀐다) |
| `SentryReportingTest` | `daily closing blocked` 이벤트의 레벨·문구·날짜·건수 태그·fingerprint |
| `AccountDomainTestConfig` | `DailyClosing` 빈 추가(`DailyClosingTest`의 따로 import는 지움) |

## 재현 → 수정

- 테스트를 먼저 바꾸고 새 생성자·메서드가 없어 컴파일이 실패하는 것을 확인한 뒤 구현했다
- 변이(모두 되돌림)

| 변이 | 결과 |
|---|---|
| 막힌 날에서 멈추지 않고 다음 날로 넘어감(`return` → `continue`) | `차대가_안_맞는_날이_있으면_그날부터_마감하지_않고_알린다` 실패 |
| `DailyClosing.close()`의 `@Transactional` 제거 | `전환과_마감은_각각_트랜잭션으로_커밋된다` 실패(자동 커밋이 꺼져 있어 반납 때 롤백) |
| 막힌 날을 늘 알림 | `영업일이_그대로면_막힌_날을_다시_알리지_않는다` 실패 |
| 앱 시작 때 마감 예외를 잡지 않음 | `앱_시작_때_마감이_실패해도_전환은_남고_알린다` 실패 |

## 검증

- `./gradlew check` 종료 코드 0, 테스트 486개 통과
- 서브 에이전트 리뷰(읽기 전용)
  - MUST FIX: 없음. 작업의 private 메서드는 다른 빈(`advanceTo`, `DailyClosing`, `TrialBalance`)을 불러 프록시를 거친다. 작업에서 `@Transactional`을 뺀 것도 맞다(휴일 확인이 잠금 밖으로 나왔다)
  - SHOULD IMPROVE
    - 시작 때 마감 실패로 앱이 내려가는 것, 일시 실패를 다음 전환까지 다시 시도하지 않는 것 → 사용자 결정으로 반영
    - `reportClosingBlocked`의 Sentry 이벤트 테스트 → 추가
    - 커밋 테스트: 준비 문장을 `try` 안으로, 연휴를 덮도록 2주 → 반영
    - 같은 함정 주석이 두 파일에 → 작업 쪽에만
  - ALTERNATIVE: 건수는 Sentry tag보다 extra가 맞지만 기존 알림과 형식을 맞춘다. 여러 인스턴스면 같은 날을 동시에 마감해 PK 위반이 난다(ShedLock·advisory lock). 지금은 단일 인스턴스
  - DEFER
    - 테스트 실행이 한국 자정을 넘기면 뒤에 뜨는 컨텍스트의 시작 마감이 전날을 커밋할 수 있다. 계좌 마감 행이 생기면 `TestAccounts`의 계좌 삭제가 외래 키에 막힌다. 테스트 프로필에서 시작 리스너를 끄는 방법을 나중에 본다
    - 데이터가 커지면 따라잡기 한 문장이 `statement_timeout`(5초)을 넘을 수 있다(③-a의 회계일 인덱스와 함께)
  - KEEP: 불균형 검사와 마감이 다른 트랜잭션인 것(전환 뒤 지난 날에는 전표가 더 들어오지 않는다), 스케줄 경로의 예상 못 한 오류는 `SchedulingConfig` 오류 처리기가 ERROR + Sentry로 보내는 것

## 바뀐 파일

- `src/main/java/com/pocketbank/account/domain/BusinessDaySwitchJob.java`
- `src/main/java/com/pocketbank/account/domain/BusinessCalendar.java`
- `src/main/java/com/pocketbank/shared/ErrorReporter.java`
- `src/main/java/com/pocketbank/account/domain/DailyClosing.java` (주석만)
- `src/test/java/com/pocketbank/account/domain/BusinessDaySwitchJobTest.java`, `BusinessDaySwitchJobCommitTest.java`, `AccountDomainTestConfig.java`, `DailyClosingTest.java`
- `src/test/java/com/pocketbank/shared/SentryReportingTest.java`
- `docs/changes/11c-closing-3b.md`, `ROADMAP.md`

## 남은 작업

- 11c에서 남은 것: 취소 기간을 회계일 기준으로(11b에서 넘어옴), 레슨 정리 문서 `11c-closing.md`
- 미뤄 둔 것: 회계일 인덱스(대량 데이터 측정 후), 마감 결과 대사, 테스트 시작 리스너, 여러 인스턴스
