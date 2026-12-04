# 레슨 11b · ④-a 영업일 전환 작업

- 범위: 현재 영업일을 "오늘(KST) 이후 첫 영업일"로 옮기는 작업. 10분마다와 앱 시작 때 돈다. 12월 휴일 누락 경고는 ④-b
- 상태: 커밋 전
- 사용자 결정
  - 자정(00:00 KST) 예약 + 앱 시작 때 한 번. 앞으로만 가서 몇 번 돌려도 같다(②에서 정함)
  - 앱 계정이 바꾸고 다음 영업일은 Java가 계산한다(②에서 정함)
  - **전환은 테이블 EXCLUSIVE 잠금을 먼저 잡는다**(이 묶음에서 정함, 아래 실험)

---

## 무엇을 막나

| 상황 | 없을 때 | 지금 |
|---|---|---|
| 토요일 00:00 | 현재 영업일이 금요일에 머문다(전환이 없다) | 월요일로 넘어간다. 주말·평일 휴일을 건너뛴다 |
| 자정에 앱이 내려가 있었다 | — | 앱 시작 때 오늘 영업일로 따라잡는다 |
| 00:00 실행이 실패했다(잠금 대기 초과·DB 순단) | — | 10분마다 돌아 10분 안에 따라잡는다. 실패는 공통 오류 처리기가 Sentry로 |
| 일요일에 앱 재시작(이미 월요일로 넘어감) | — | 되돌리지 않는다(`WHERE business_date < :target`) |
| 거래가 끊이지 않고 이어지는 자정 | 행 UPDATE가 끝내 잠금을 못 얻고 문장 상한(5초)에 실패(실험) | 테이블 잠금으로 줄을 서 약 1초 안에 끝난다 |

### 실험: 공유 잠금이 이어지면 전환이 밀린다

②·③-a 리뷰가 짚은 우려(확인 안 함)를 테스트로 확인했다. 거래 4개가 75ms 간격으로 겹쳐 공유 잠금(`FOR SHARE`)을 300ms씩 끊임없이 잡는 동안 전환 UPDATE를 돌렸다.

| 전환 방식 | 결과 |
|---|---|
| 행 UPDATE만 | `QueryTimeoutException: canceling statement due to statement timeout` (5.5초). 새 공유 잠금이 기다리는 UPDATE를 건너뛰고 합류해, 행이 공유 잠금에서 풀리는 순간이 없다. 재시도해도 같은 이유로 다시 밀린다 |
| `LOCK TABLE business_day IN EXCLUSIVE MODE` 뒤 UPDATE | 약 1.1초에 통과. 테이블 잠금은 순서대로 줄을 선다. 이미 잡힌 ROW SHARE(진행 중 거래)가 끝나길 기다리는 동안 새 거래의 ROW SHARE는 전환 뒤에 선다 |

대안이었던 advisory lock(DB가 강제하지 않는 약속)과 재시도만 두기(근본 해결 아님)는 사용자 결정으로 고르지 않았다.

## 운영 코드 diff

`BusinessDaySwitchJob`과 `V19`는 새 파일이다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java
index 76b1aca..19b8ee4 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java
@@ -4,8 +4,8 @@ import java.time.LocalDate;
 import org.springframework.jdbc.core.simple.JdbcClient;
 import org.springframework.stereotype.Component;
 
-// 은행 영업일(business_day)
-// SQL 인 이유: business_day 는 엔티티가 없는 한 행짜리 테이블이다
+// 은행 영업일(business_day)과 휴일(holidays)
+// SQL 인 이유: 둘 다 엔티티가 없는 설정성 테이블이다
 @Component
 class BusinessCalendar {
 
@@ -25,4 +25,34 @@ class BusinessCalendar {
                 .query(LocalDate.class)
                 .single();
     }
+
+    // date 를 포함해 그 뒤 첫 영업일. 주말은 요일로, 평일 휴일은 holidays 로 본다
+    LocalDate firstBusinessDayOnOrAfter(LocalDate date) {
+        return jdbcClient.sql("""
+                        SELECT MIN(d)
+                          FROM (SELECT CAST(:date AS DATE) + i AS d FROM generate_series(0, 30) AS i) AS days
+                         WHERE EXTRACT(ISODOW FROM d) < 6
+                           AND d NOT IN (SELECT holiday_date FROM holidays)
+                        """).param("date", date).query(LocalDate.class).single();
+    }
+
+    // 현재 영업일을 target 으로 옮긴다. 앞으로만 가서 몇 번 불러도 같고, 이미 넘어간 영업일을 되돌리지 않는다
+    // 함정: 행 UPDATE 만 하면 공유 잠금(FOR SHARE)이 끊이지 않을 때 끝내 잠금을 못 얻는다. 새 공유 잠금이 기다리는 UPDATE 를
+    // 건너뛰어 합류하기 때문이다. 테이블 잠금은 순서대로 줄을 서 새 거래가 전환 뒤에 선다
+    // 이미 넘어갔으면 잠그지 않고 끝낸다. 테이블 잠금 동안 새 거래가 줄을 서므로 바꿀 때만 잡는다
+    boolean advanceTo(LocalDate target) {
+        LocalDate current = jdbcClient
+                .sql("SELECT business_date FROM business_day")
+                .query(LocalDate.class)
+                .single();
+        if (!current.isBefore(target)) {
+            return false;
+        }
+        jdbcClient.sql("LOCK TABLE business_day IN EXCLUSIVE MODE").update();
+        return jdbcClient
+                        .sql("UPDATE business_day SET business_date = :target WHERE business_date < :target")
+                        .param("target", target)
+                        .update()
+                == 1;
+    }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessDaySwitchJob.java b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessDaySwitchJob.java
new file mode 100644
index 0000000..c521b90
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessDaySwitchJob.java
@@ -0,0 +1,42 @@
+package com.pocketbank.account.domain;
+
+import java.time.Clock;
+import java.time.LocalDate;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.boot.context.event.ApplicationReadyEvent;
+import org.springframework.context.event.EventListener;
+import org.springframework.scheduling.annotation.Scheduled;
+import org.springframework.stereotype.Component;
+import org.springframework.transaction.annotation.Transactional;
+
+// 영업일 전환: 오늘(KST) 이후 첫 영업일로 현재 영업일을 옮긴다. 휴일 자정에는 다음 영업일로 넘어간다
+@Component
+class BusinessDaySwitchJob {
+
+    private static final Logger log = LoggerFactory.getLogger(BusinessDaySwitchJob.class);
+
+    private final BusinessCalendar businessCalendar;
+    private final Clock clock;
+
+    BusinessDaySwitchJob(BusinessCalendar businessCalendar, Clock clock) {
+        this.businessCalendar = businessCalendar;
+        this.clock = clock;
+    }
+
+    // 앱 시작 때도 돈다. 자정에 앱이 내려가 있었으면 전날 영업일에 머물러 그 사이 거래가 전날 장부에 들어간다
+    // 시작 때 실패하면 앱이 뜨지 않는다. 영업일이 틀린 채 거래를 받는 것보다 낫다
+    // 함정: 이 트랜잭션에서 계좌 등 다른 행을 잠그지 않는다. 거래는 계좌 → 영업일 순서로 잠가 데드락이 난다
+    @Scheduled(cron = "${pocketbank.business-day.switch-cron}", zone = "Asia/Seoul")
+    @EventListener(ApplicationReadyEvent.class)
+    @Transactional
+    void switchBusinessDay() {
+        LocalDate today = LocalDate.ofInstant(clock.instant(), DailyTransferLimit.BANK_ZONE);
+        LocalDate target = businessCalendar.firstBusinessDayOnOrAfter(today);
+        if (businessCalendar.advanceTo(target)) {
+            log.info("business day switched to {}", target);
+        } else {
+            log.info("business day unchanged (target {})", target);
+        }
+    }
+}
diff --git a/hyunsu/src/main/resources/application.yml b/hyunsu/src/main/resources/application.yml
index 22e2e63..222aaba 100644
--- a/hyunsu/src/main/resources/application.yml
+++ b/hyunsu/src/main/resources/application.yml
@@ -71,3 +71,7 @@ pocketbank:
   reconciliation:
     # 원장 ↔ 잔액 대사 시각(한국 시간, 초 분 시 일 월 요일). "-" 면 끈다
     cron: "0 0 3 * * *"
+  business-day:
+    # 영업일 전환 시각(한국 시간). 00:00 이 실패해도 그날이 전날 영업일에 머물지 않게 00:50 까지 10분마다 다시 돈다
+    # (이미 넘어갔으면 아무것도 하지 않는다). 앱 시작 때도 한 번 돈다
+    switch-cron: "0 0/10 0 * * *"
diff --git a/hyunsu/src/main/resources/db/migration/V19__grant_business_day_table_update.sql b/hyunsu/src/main/resources/db/migration/V19__grant_business_day_table_update.sql
new file mode 100644
index 0000000..1f510b2
--- /dev/null
+++ b/hyunsu/src/main/resources/db/migration/V19__grant_business_day_table_update.sql
@@ -0,0 +1,3 @@
+-- 영업일 전환은 UPDATE 전에 테이블을 EXCLUSIVE 로 잠근다(BusinessCalendar.advanceTo). LOCK TABLE 은 테이블 단위 UPDATE 권한이 있어야 한다
+-- id 컬럼 UPDATE 도 함께 열리지만 CHECK (id) 라 TRUE 말고는 바꿀 수 없다
+GRANT UPDATE ON business_day TO pocketbank_app;
```

- `advanceTo`: 잠그지 않고 먼저 읽어 이미 넘어갔으면 끝낸다. 종일 10분마다 돌고 인스턴스마다 시작 때 돌아서, 바꿀 때만 테이블 잠금을 잡아 거래가 줄 서는 일을 줄인다. 잠근 뒤 UPDATE의 `WHERE <`가 경합(두 인스턴스 동시 전환)을 다시 막는다
- 전환 트랜잭션은 business_day만 잡는다. 거래는 멱등 기록 → 계좌 → business_day 순서라, 전환이 계좌를 잡으면 순환 대기(데드락)가 된다
- 앱 시작 때 실패하면 앱이 뜨지 않는다(`ApplicationReadyEvent` 리스너 예외. Spring Boot 동작은 실행해 확인하지 않음). 영업일이 틀린 채 거래를 받는 것보다 낫다고 판단했다. 거래가 몰리는 시각의 배포에서 잠금 대기 상한(3초)에 걸리면 배포가 실패할 수 있다
- V19: `LOCK TABLE`은 테이블 단위 UPDATE 권한이 필요하다. `id` UPDATE도 열리지만 `CHECK (id)`라 TRUE 말고는 바꿀 수 없다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `BusinessDaySwitchJobTest`(새 파일) | 평일 자정 → 그날, 토요일 자정 → 월요일, 평일 휴일(성탄절) 건너뜀, 앞으로만(일요일 재시작에 월요일 유지), 자정을 놓친 뒤 시작하면 따라잡기. 고정 Clock, 롤백 트랜잭션 |
| `BusinessDaySwitchJobCommitTest`(새 파일) | 컨텍스트의 빈(프록시)을 트랜잭션 밖에서 불러 소유자 연결로 커밋을 확인 |
| `BusinessCalendarTest` | 전환을 같은 값 UPDATE 대신 실제 `advanceTo` + 롤백으로. 거래 4개가 계속 겹쳐도 전환이 3초 안에 끝난다(전용 스레드 풀 4개, 각 거래가 2번 이상 돌았는지 단언) |
| `BusinessCalendarTableTest` | 앱 계정에 `business_day` 테이블 UPDATE 권한 |
| `application.properties`(테스트) | `pocketbank.business-day.switch-cron=-`. 테스트가 자정에 돌면 실제 전환이 끼어든다 |

## 재현 → 수정

| 테스트 | 수정 전 | 수정 후 |
|---|---|---|
| `BusinessDaySwitchJobTest` 5개 | 작업 없음(컴파일 실패) | 통과 |
| `거래가_끊이지_않고_겹쳐도_전환은_잠금_대기_상한_안에_끝난다` | 행 UPDATE만: `statement timeout`(5.5초) | 테이블 잠금: 통과(약 1.1초) |
| 변이: `LOCK TABLE` 제거 | — | 위 테스트 실패(`QueryTimeoutException`) |
| 변이: 작업의 `@Transactional` 제거 | — | `BusinessDaySwitchJobCommitTest` 실패(값이 2000-01-03에 남음: auto-commit 꺼짐 + 트랜잭션 없음 → 커넥션 반납 때 롤백) |

## 검증

- `./gradlew check` 종료 코드 0, 테스트 496개 통과
- 서브 에이전트 리뷰(읽기 전용)
  - MUST FIX: 없음
  - SHOULD IMPROVE
    - 프록시로 실제 `@Transactional`이 적용되는지 보는 테스트가 없다 → `BusinessDaySwitchJobCommitTest` 추가. 리뷰어의 추론("빠지면 조용히 사라진다")을 변이로 확인했다
    - 00:00 실행이 한 번 실패하면 그날 하루가 전날 영업일 → 재실행(멱등). 처음엔 00:50까지 10분마다로 했다가 사용자 제안으로 종일 10분마다(`0 */10 * * * *`), "unchanged" 로그는 `debug`(하루 144번이라 "switched"가 묻힌다)
    - 바꿀 게 없어도 매번 EXCLUSIVE → 잠그지 않는 사전 확인
    - 실험 테스트가 공용 풀이라 코어가 적으면 4개가 동시에 돌지 않을 수 있다 → 전용 풀 + 반복 횟수 단언
    - 앱 시작 때 실패하면 앱이 안 뜬다 → 결정으로 주석·문서에 남김
    - (미룸) 시간대 상수를 이체 한도 클래스(`DailyTransferLimit.BANK_ZONE`)에서 가져다 쓴다. 공용 위치로 옮길지는 나중에
  - ALTERNATIVE: 전환 문장만 짧은 `SET LOCAL lock_timeout` + 재시도(거래가 줄 서는 시간 단축), 권한을 넓히지 않는 `SECURITY DEFINER` 함수
  - DEFER: 전환이 기다리는 동안 새 거래는 계좌 잠금을 쥔 채 줄을 선다(각자 3초 상한). 자정 부하 측정은 이후. 휴일 데이터는 2027년까지
  - KEEP: EXCLUSIVE↔ROW SHARE 충돌과 공정성, 데드락 없음, `@SpringBootTest` 시작 때 전환은 앞으로만 가서 간섭 없음, 여러 인스턴스는 `WHERE <`로 멱등, 31일 동안 영업일이 없는 경우는 분기를 두지 않음(가상 방어), 롤백으로 흔적 없애기

## 바뀐 파일

- `src/main/java/com/pocketbank/account/domain/BusinessDaySwitchJob.java` (새 파일)
- `src/main/java/com/pocketbank/account/domain/BusinessCalendar.java`
- `src/main/resources/db/migration/V19__grant_business_day_table_update.sql` (새 파일)
- `src/main/resources/application.yml`
- 테스트: `BusinessDaySwitchJobTest`(새), `BusinessDaySwitchJobCommitTest`(새), `BusinessCalendarTest`, `BusinessCalendarTableTest`, `src/test/resources/application.properties`
- `docs/changes/11b-business-day-5.md`, `ROADMAP.md`

## 남은 작업

- 11c: 일 마감이 들어오면 10분마다 도는 전환이 마감을 앞지르지 않게 조건을 더한다

- ④-b 12월에 내년 휴일이 없으면 Sentry 경고, 레슨 정리 문서 `11b-business-day.md`
