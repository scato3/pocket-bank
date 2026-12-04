# 레슨 11b · ② 현재 영업일을 공유 잠금으로 읽기

- 범위: `BusinessCalendar.lockCurrentBusinessDate()`와 그에 필요한 권한(V17). 전표에 회계일을 넣는 건 ③, 전환 작업은 ④
- 상태: 커밋 전
- 사용자 결정
  - 거래가 현재 영업일을 Java에서 `FOR SHARE`로 읽어 회계일로 넣는다(③)
  - 전환은 앱 계정 UPDATE + Java 계산, 앱 시작 때도 한 번(멱등), 12월에 내년 휴일이 없으면 Sentry 경고(④)

---

## 무엇을 막나

| 상황 | 잠금 없이 읽으면 | `FOR SHARE`로 읽으면 |
|---|---|---|
| 23:59:59에 영업일 D를 읽은 입금이 00:00:00.2에 커밋, 전환은 00:00:00.1 | 전환이 먼저 끝나 D일 장부가 넘어간 뒤 D 전표가 늦게 들어온다(마감 집계에서 빠진다) | 전환 UPDATE가 그 입금이 끝날 때까지 기다린다. 전환 뒤 시작한 거래는 새 영업일을 읽는다 |
| 평소 거래끼리 | — | 공유 잠금끼리는 서로 막지 않아 줄 서지 않는다 |

잠금 모드: 전환은 키가 아닌 컬럼(`business_date`)만 바꿔 `FOR NO KEY UPDATE`를 잡는다. 이것과 충돌하는 가장 약한 모드가 `FOR SHARE`다. `FOR KEY SHARE`는 충돌하지 않아 전환을 못 막고, `FOR UPDATE`·`FOR NO KEY UPDATE`는 거래끼리 서로 막는다.

## 운영 코드 diff

둘 다 새 파일이다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java
new file mode 100644
index 0000000..2b4614a
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java
@@ -0,0 +1,27 @@
+package com.pocketbank.account.domain;
+
+import java.time.LocalDate;
+import org.springframework.jdbc.core.simple.JdbcClient;
+import org.springframework.stereotype.Component;
+
+// 은행 영업일(business_day)
+// SQL 인 이유: business_day 는 엔티티가 없는 한 행짜리 테이블이다
+@Component
+class BusinessCalendar {
+
+    private final JdbcClient jdbcClient;
+
+    BusinessCalendar(JdbcClient jdbcClient) {
+        this.jdbcClient = jdbcClient;
+    }
+
+    // 전표의 회계일. 호출한 트랜잭션이 끝날 때까지 공유 잠금을 쥔다
+    // 함정: 잠금 없이 읽으면 자정 직전에 읽은 거래가 전환 뒤에 커밋돼, 이미 넘어간 영업일 장부에 늦게 들어간다
+    // 공유 잠금끼리는 막지 않아 거래끼리는 줄 서지 않고, 전환 UPDATE 만 진행 중인 거래를 기다린다
+    LocalDate lockCurrentBusinessDate() {
+        return jdbcClient
+                .sql("SELECT business_date FROM business_day FOR SHARE")
+                .query(LocalDate.class)
+                .single();
+    }
+}
diff --git a/hyunsu/src/main/resources/db/migration/V17__grant_business_day_update.sql b/hyunsu/src/main/resources/db/migration/V17__grant_business_day_update.sql
new file mode 100644
index 0000000..d89c258
--- /dev/null
+++ b/hyunsu/src/main/resources/db/migration/V17__grant_business_day_update.sql
@@ -0,0 +1,4 @@
+-- 앱 계정이 현재 영업일을 바꾸고(영업일 전환 작업), 거래가 그 행을 공유 잠금(FOR SHARE)으로 읽게 한다
+-- 함정: SELECT … FOR SHARE 도 그 테이블의 UPDATE 권한이 있어야 한다. SELECT 권한만으로는 "permission denied" 다
+-- 날짜 컬럼만 준다. 행을 지우면 현재 영업일이 없어진다
+GRANT UPDATE (business_date) ON business_day TO pocketbank_app;
```

- V17: PostgreSQL은 `SELECT … FOR SHARE`에도 그 테이블 한 컬럼 이상의 UPDATE 권한을 요구한다. 전환 작업(④)도 이 컬럼을 바꾸므로 날짜 컬럼 UPDATE 하나로 둘 다 된다. `id` UPDATE·INSERT·DELETE는 주지 않는다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `BusinessCalendarTest`(새 파일) | 현재 영업일을 돌려준다. 실제로 커밋하는 트랜잭션 둘을 겹쳐: 첫 거래가 읽고 끝나지 않은 동안 다른 거래도 바로 읽고, 전환 UPDATE는 `pg_blocking_pids`로 막힌 것을 확인한 뒤 첫 거래가 끝나면 진행. 전환 UPDATE는 같은 값으로 바꿔 흔적을 남기지 않는다 |
| `BusinessCalendarTableTest` | 권한 단언: `business_day`는 날짜 UPDATE 가능, `id` UPDATE·INSERT 불가 |
| `AccountDomainTestConfig` | `BusinessCalendar.class` 등록 |

## 재현 → 수정

| 테스트 | 수정 전 | 수정 후 |
|---|---|---|
| `BusinessCalendarTest` | 클래스 없음(컴파일 실패) → 클래스만 만들고 V17 없이: `permission denied for table business_day` | 통과 |
| 변이: `FOR SHARE` 제거 | — | 실패(`ConditionTimeoutException`: 전환 UPDATE가 기다리지 않음) |

## 검증

- `./gradlew check` 종료 코드 0, 테스트 486개 통과
- 서브 에이전트 리뷰(읽기 전용)
  - MUST FIX: 없음
  - SHOULD IMPROVE
    - ③에서 영업일은 거래 **마지막**(계좌 잠금·검사 뒤, 전표 만들기 직전)에 읽는다. 정합성과 데드락은 위치와 무관하지만(전환은 이 한 행만 잡는다), 앞에서 읽으면 멱등 키 대기·계좌 잠금 대기 동안 공유 잠금을 쥐어 전환이 그만큼 더 기다린다 → ③에서 반영
    - V17 주석 "행을 더하면 둘이 된다"는 V16의 PK+CHECK가 이미 막는다 → "행을 지우면 현재 영업일이 없어진다"로 고침
    - `BusinessCalendar` 주석이 V16과 겹치고 아직 안 읽는 `holidays`를 언급 → 고침
    - (`business_day` DELETE 불가 단언이 없다는 지적은 이미 있어 해당 없음)
  - ALTERNATIVE: advisory lock(`pg_advisory_xact_lock_shared`)은 행에 쓰기·multixact가 없고 대기열이 FIFO지만 DB가 강제하지 않는 약속이다. 앱 메모리 캐시 + 마감 컷오프(새 거래 잠깐 차단)는 노드가 여러 대일 때. 한 행 공유 잠금 비용(행 쓰기·WAL·multixact)은 수백~수천 TPS 전에는 의미 없다(측정 안 함)
  - DEFER(④에서 다룬다)
    - 공유 잠금이 끊이지 않으면 전환 UPDATE가 계속 밀려 `lock_timeout`(3초)에 실패할 수 있다(리뷰어 기억 기반, 실험 안 함) → 전환은 멱등이니 재시도, 또는 전환 트랜잭션만 `SET LOCAL lock_timeout`
    - 전환이 커밋된 뒤 기다리던 거래가 새 날짜를 받는지 테스트(값을 실제로 바꿔야 해서 원복과 함께)
    - V16의 회계일 기본값: Java가 넣게 되면 잠금 없는 경로이고 Java가 빠뜨려도 조용히 채운다 → ③에서 지울지 정한다
    - 취소 기간 검사(`requireSameBankDay`)는 달력 날짜 기준이라 회계일과 다르다 → 11c에서
  - KEEP: `FOR SHARE` 모드, V17 최소 권한, 잠금 대기 테스트(잠금 제거·`FOR KEY SHARE`·`FOR UPDATE` 변이 모두 잡힌다), 같은 값 UPDATE

## 바뀐 파일

- `src/main/java/com/pocketbank/account/domain/BusinessCalendar.java` (새 파일)
- `src/main/resources/db/migration/V17__grant_business_day_update.sql` (새 파일)
- `src/test/java/com/pocketbank/account/domain/BusinessCalendarTest.java` (새 파일)
- `src/test/java/com/pocketbank/account/BusinessCalendarTableTest.java`
- `src/test/java/com/pocketbank/account/domain/AccountDomainTestConfig.java`
- `docs/changes/11b-business-day-2.md`, `ROADMAP.md`

## 남은 작업

- ③ 전표 엔티티에 회계일 매핑, 서비스가 거래 마지막에 `lockCurrentBusinessDate()`로 읽어 넣기, V16 기본값을 지울지 결정
- ④ 영업일 전환 작업(자정·앱 시작, 재시도), 휴일 누락 경고
