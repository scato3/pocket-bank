# 레슨 11b · ④-b 휴일 누락 경고

- 범위: 영업일 전환 때 12월이면 내년 휴일이 있는지 보고, 없으면 WARNING 로그 + Sentry
- 상태: 커밋 전
- 사용자 결정: 12월에 내년 휴일이 0건이면 Sentry(②에서 정함). 영업일이 실제로 바뀐 실행에서만 본다(10분마다 보면 12월 내내 하루 144번)

---

## 무엇을 막나

| 상황 | 없을 때 | 지금 |
|---|---|---|
| 12월인데 다음 해 휴일 마이그레이션을 아직 안 넣음 | 1월 1일부터 휴일이 평일로 취급돼, 휴일 거래가 그날 회계일로 들어간다. 아무도 모른다 | 12월 영업일 전환마다(약 20번) Sentry `holidays missing for next year`(`holidayYear` 태그, 고정 fingerprint) |

## 운영 코드 diff

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java
index 19b8ee4..f673b1e 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java
@@ -55,4 +55,14 @@ class BusinessCalendar {
                         .update()
                 == 1;
     }
+
+    boolean hasHolidaysIn(int year) {
+        return jdbcClient
+                .sql(
+                        "SELECT EXISTS (SELECT 1 FROM holidays"
+                                + " WHERE holiday_date >= make_date(:year, 1, 1) AND holiday_date < make_date(:year + 1, 1, 1))")
+                .param("year", year)
+                .query(Boolean.class)
+                .single();
+    }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessDaySwitchJob.java b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessDaySwitchJob.java
index 9a13d3d..a7c3652 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessDaySwitchJob.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessDaySwitchJob.java
@@ -1,7 +1,9 @@
 package com.pocketbank.account.domain;
 
+import com.pocketbank.shared.ErrorReporter;
 import java.time.Clock;
 import java.time.LocalDate;
+import java.time.Month;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
 import org.springframework.boot.context.event.ApplicationReadyEvent;
@@ -17,10 +19,12 @@ class BusinessDaySwitchJob {
     private static final Logger log = LoggerFactory.getLogger(BusinessDaySwitchJob.class);
 
     private final BusinessCalendar businessCalendar;
+    private final ErrorReporter errorReporter;
     private final Clock clock;
 
-    BusinessDaySwitchJob(BusinessCalendar businessCalendar, Clock clock) {
+    BusinessDaySwitchJob(BusinessCalendar businessCalendar, ErrorReporter errorReporter, Clock clock) {
         this.businessCalendar = businessCalendar;
+        this.errorReporter = errorReporter;
         this.clock = clock;
     }
 
@@ -35,8 +39,18 @@ class BusinessDaySwitchJob {
         LocalDate target = businessCalendar.firstBusinessDayOnOrAfter(today);
         if (businessCalendar.advanceTo(target)) {
             log.info("business day switched to {}", target);
+            warnIfNextYearHolidaysMissing(today);
         } else {
             log.debug("business day unchanged (target {})", target);
         }
     }
+
+    // 영업일이 바뀔 때만 본다. 10분마다 보면 12월 내내 하루 144번 경고한다
+    private void warnIfNextYearHolidaysMissing(LocalDate today) {
+        int nextYear = today.getYear() + 1;
+        if (today.getMonth() == Month.DECEMBER && !businessCalendar.hasHolidaysIn(nextYear)) {
+            log.warn("holidays missing for next year nextYear={}", nextYear);
+            errorReporter.reportMissingHolidays(nextYear);
+        }
+    }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
index f078bcf..24fde35 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
@@ -48,4 +48,12 @@ public class ErrorReporter {
             scope.setFingerprint(List.of("journal-entry-unbalanced"));
         });
     }
+
+    // 다음 해 휴일 마이그레이션 누락. 돈이 틀어지진 않지만 휴일 거래의 회계일이 어긋나 WARNING 으로 보낸다
+    public void reportMissingHolidays(int year) {
+        scopes.captureMessage("holidays missing for next year", SentryLevel.WARNING, scope -> {
+            scope.setTag("holidayYear", String.valueOf(year));
+            scope.setFingerprint(List.of("holidays-missing"));
+        });
+    }
 }
```

- WARNING 레벨: 돈 금액은 틀어지지 않고 회계일이 어긋난다. 대사 불일치·불균형 전표(ERROR)와 구분한다
- 여러 인스턴스가 떠 있어도 `advanceTo`가 true를 돌려주는 쪽은 하나뿐이라 경고가 겹치지 않는다
- 검사는 전환 트랜잭션 안, 테이블 EXCLUSIVE 잠금을 쥔 채 돈다. 쿼리 한 번과 Sentry 큐 적재라 밀리초 단위다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `BusinessDaySwitchJobTest` | 12월 전환에 내년 휴일이 없으면 경고, 있으면 없음(2026→2027 데이터), 12월이 아니면 안 봄, 영업일이 안 바뀌면 안 봄. 휴일이 들어올 일 없는 2099년으로 본다. 생성자에 `ErrorReporter`(목) |
| `BusinessDaySwitchJobCommitTest` | `ErrorReporter` 빈 등록 |
| `SentryReportingTest` | 이벤트 모양: WARNING, 메시지, `holidayYear` 태그, fingerprint `holidays-missing` |

## 재현 → 수정

| 테스트 | 수정 전 | 수정 후 |
|---|---|---|
| 새 테스트 4개 + Sentry 1개 | `reportMissingHolidays` 없음(컴파일 실패) | 통과 |
| 변이: 12월 조건 제거 | — | `십이월이_아니면_보지_않는다` 실패 |
| 변이: 바뀔 때만이 아니라 매번 확인 | — | `영업일이_바뀌지_않으면_보지_않는다` 실패 |

변이는 2099년으로 바꾼 뒤에도 다시 돌려 확인했다.

## 검증

- `./gradlew check` 종료 코드 0, 테스트 501개 통과
- 서브 에이전트 리뷰(읽기 전용)
  - MUST FIX: 없음
  - SHOULD IMPROVE(반영)
    - 테스트가 "2028년 휴일이 아직 없다"는 지금 데이터에 기댔다. 2028 휴일을 넣는 순간(이 기능이 요구하는 바로 그 작업) 경고 테스트는 실패하고, 나머지 둘은 변이가 있어도 통과해 아무것도 검증하지 않게 된다 → 2099년으로
    - "휴일은 해마다 마이그레이션으로" 주석이 V16과 겹친다 → 작업에는 "바뀔 때만 보는 이유"만. 테스트 주석(이름 반복)도 지움
  - ALTERNATIVE
    - `EXTRACT(YEAR …)`는 인덱스를 못 쓴다 → 날짜 범위 조건(`make_date`)으로 바꿈(16행이라 성능 이유는 아니고 날짜 컬럼의 관용)
    - 태그 `year`는 너무 일반적 → `holidayYear`. 로그 "year year={}" → `nextYear={}`
    - 검사가 EXCLUSIVE 잠금을 쥔 채 돈다. 커밋 뒤 실행(`@TransactionalEventListener(AFTER_COMMIT)`)으로 나눌 수 있지만 지금은 밀리초라 복잡도만 는다
  - DEFER(사용자 결정 범위 밖이라 레슨 문서에 남김)
    - 12월에만 보면 12월 경고를 놓친 채 1월로 넘어가면 그때부터 경고가 멈춘다(피해는 1월부터 시작). "올해 휴일이 없으면 달에 상관없이"를 더하면 메워진다
    - 월력요항은 6월 말 발표, 연말은 배포 동결이 흔하다. 실무라면 7월부터 경고하는 편이 여유 있다
    - 한 건이라도 있으면 통과라 일부 누락·임시공휴일 누락은 못 잡는다(외부 원천 없이는 알 방법이 없다)
  - KEEP: 바뀔 때만 검사, "오늘"은 주입 Clock 기준 KST 달력 날짜, Sentry 이벤트 모양 일관성, 실제 시계로 도는 커밋 테스트(지금은 2027 휴일이 있어 경고 없음)

## 바뀐 파일

- `src/main/java/com/pocketbank/account/domain/BusinessDaySwitchJob.java`
- `src/main/java/com/pocketbank/account/domain/BusinessCalendar.java`
- `src/main/java/com/pocketbank/shared/ErrorReporter.java`
- 테스트: `BusinessDaySwitchJobTest`, `BusinessDaySwitchJobCommitTest`, `SentryReportingTest`
- `docs/changes/11b-business-day-6.md`, `docs/changes/11b-business-day.md`(레슨 정리), `ROADMAP.md`

## 남은 작업

- 레슨 11b 완료. 다음은 11c 일 마감
