# 레슨 11c · ③-a 마감 계산 (`DailyClosing`)

- 범위: 지난 회계일 하루를 마감하는 컴포넌트. 날짜를 고르고, 마감 기록·계정과목별 일계·계좌별 마감 잔액을 한 트랜잭션에 넣는다. 전환 작업에 연결하고 불일치를 알리는 것은 ③-b
- 상태: 푸시
- 사용자 결정
  - 계산은 SQL `INSERT … SELECT`(앱으로 행을 끌어오지 않는다)
  - 밀린 날은 하루에 한 트랜잭션, 날짜 순서대로. 시산이 안 맞는 날에서 멈춘다(③-b)
  - 마감할 날짜는 영업일 + 전표가 있는 날(소급한 주말 회계일). 처음이면 가장 이른 회계일부터
  - 전환 작업이 전환 커밋 뒤에 부른다(③-b)

---

## 설계

| 메서드 | 하는 일 |
|---|---|
| `DailyClosing.findDatesToClose()` | 마지막 마감 다음 날(없으면 가장 이른 회계일)부터 현재 영업일 전날까지, 영업일이거나 전표가 있는 날 |
| `TrialBalance.findUnbalancedEntryIds(date)` | 그날 차대가 안 맞거나 줄이 없는 전표. 하나라도 있으면 그날은 마감하지 않는다 |
| `DailyClosing.close(date)` | 마감 기록 → 계정과목별 일계 → 계좌별 마감 잔액. 이미 마감한 날이면 PK 위반으로 전부 롤백 |

- 전일 잔액은 그날 이전의 마지막 마감 행이다. 거래가 뜸한 계좌는 며칠 전 행에서 이어지고, 없으면 0
- 계정과목은 계정과목표에서 시작해 그날 줄이 없는 계정도 증감 0으로 남긴다. 다음 날 전일 잔액이 된다
- 부호는 계정과목표의 정상 방향(`normal_side`)으로 정한다. 현금은 차변, 고객예금은 대변이 늘린다
- 역분개는 취소한 날의 전표라 그날 변동으로 들어간다

## 운영 코드

### `DailyClosing.java` (새 파일)

```java
package com.pocketbank.account.domain;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// 일 마감: 지난 회계일 하루의 계정과목별 일계와 계좌별 마감 잔액을 남긴다
// SQL 인 이유: 마감 테이블·계정과목표는 엔티티가 없고, 전날 마감 + 그날 원장 집계를 INSERT … SELECT 한 문장으로 넣는다
// 함정: 날짜 순서대로, 영업일 전환이 커밋된 뒤에만 마감한다. 앞날이 비면 전일 잔액이 틀리고, 전환 전이면 그날 전표가 더 들어온다
@Component
class DailyClosing {

    private final JdbcClient jdbcClient;
    private final Clock clock;

    DailyClosing(JdbcClient jdbcClient, Clock clock) {
        this.jdbcClient = jdbcClient;
        this.clock = clock;
    }

    // 마지막 마감 다음 날부터 현재 영업일 전날까지의 영업일과 전표가 있는 날(소급한 주말 회계일). 처음이면 가장 이른 회계일부터
    @Transactional(readOnly = true)
    List<LocalDate> findDatesToClose() {
        return jdbcClient.sql("""
                        SELECT d
                          FROM (SELECT COALESCE((SELECT MAX(business_date) + 1 FROM daily_closings),
                                                (SELECT MIN(accounting_date) FROM journal_entries)) AS first_date,
                                       (SELECT business_date - 1 FROM business_day) AS last_date) AS bounds
                          CROSS JOIN LATERAL (SELECT bounds.first_date + i AS d
                                                FROM generate_series(0, bounds.last_date - bounds.first_date) AS i) AS days
                         WHERE (EXTRACT(ISODOW FROM d) < 6 AND d NOT IN (SELECT holiday_date FROM holidays))
                            OR EXISTS (SELECT 1 FROM journal_entries e WHERE e.accounting_date = d)
                         ORDER BY d
                        """).query(LocalDate.class).list();
    }

    // 마감 기록과 두 집계를 한 트랜잭션에 넣는다. 이미 마감한 날이면 PK 위반으로 전부 롤백된다
    // 부르기 전에 TrialBalance.findUnbalancedEntryIds(date) 가 비어 있는지 본다
    // 전일 잔액은 date 이전의 마지막 마감 행이다. 거래가 뜸한 계좌는 며칠 전 행이고, 없으면 0
    @Transactional
    void close(LocalDate date) {
        jdbcClient
                .sql("INSERT INTO daily_closings (business_date, closed_at) VALUES (:date, :closedAt)")
                .param("date", date)
                .param("closedAt", Timestamp.from(clock.instant()))
                .update();
        // 그날 줄을 계정과목별로 한 번 모은 뒤 계정과목표에 붙인다. 줄이 없는 계정도 증감 0 으로 남아 다음 날 전일 잔액이 된다
        jdbcClient.sql("""
                        INSERT INTO daily_ledger_balances
                               (business_date, ledger_account, opening_balance, debit_total, credit_total, closing_balance)
                        WITH day AS (
                                SELECT l.ledger_account,
                                       SUM(l.amount) FILTER (WHERE l.side = 'DEBIT') AS debit,
                                       SUM(l.amount) FILTER (WHERE l.side = 'CREDIT') AS credit
                                  FROM journal_entries e
                                  JOIN journal_lines l ON l.journal_entry_id = e.id
                                 WHERE e.accounting_date = :date
                                 GROUP BY l.ledger_account)
                        SELECT :date, la.code, t.opening, t.debit, t.credit,
                               t.opening + CASE la.normal_side WHEN 'DEBIT' THEN t.debit - t.credit
                                                               ELSE t.credit - t.debit END
                          FROM ledger_accounts la
                          LEFT JOIN day ON day.ledger_account = la.code
                          CROSS JOIN LATERAL (
                                SELECT COALESCE(day.debit, 0) AS debit,
                                       COALESCE(day.credit, 0) AS credit,
                                       COALESCE((SELECT p.closing_balance
                                                   FROM daily_ledger_balances p
                                                  WHERE p.ledger_account = la.code AND p.business_date < :date
                                                  ORDER BY p.business_date DESC
                                                  LIMIT 1), 0) AS opening
                          ) t
                        """).param("date", date).update();
        // 고객예금 줄의 정상 방향 증감. 계좌를 가리키는 다른 계정(대출 등)이 생기면 그 줄은 따로 센다
        jdbcClient.sql("""
                        INSERT INTO daily_account_balances (business_date, account_id, closing_balance)
                        SELECT :date, c.account_id,
                               COALESCE((SELECT p.closing_balance
                                           FROM daily_account_balances p
                                          WHERE p.account_id = c.account_id AND p.business_date < :date
                                          ORDER BY p.business_date DESC
                                          LIMIT 1), 0) + c.change
                          FROM (SELECT l.account_id,
                                       SUM(CASE WHEN l.side = la.normal_side THEN l.amount ELSE -l.amount END) AS change
                                  FROM journal_entries e
                                  JOIN journal_lines l ON l.journal_entry_id = e.id
                                  JOIN ledger_accounts la ON la.code = l.ledger_account
                                 WHERE e.accounting_date = :date AND l.ledger_account = 'CUSTOMER_DEPOSIT'
                                 GROUP BY l.account_id) c
                        """).param("date", date).update();
    }
}
```

### `TrialBalance.java`

```diff
@@ -1,6 +1,7 @@
 package com.pocketbank.account.domain;
 
 import java.math.BigDecimal;
+import java.time.LocalDate;
 import java.util.List;
 import org.springframework.jdbc.core.simple.JdbcClient;
 import org.springframework.stereotype.Component;
@@ -56,15 +57,31 @@ class TrialBalance {
     // 줄이 없는 전표는 차변·대변이 둘 다 0 이라 줄 수도 함께 본다
     @Transactional(readOnly = true)
     List<Long> findUnbalancedEntryIds() {
-        return jdbcClient.sql("""
-                        SELECT e.id
-                          FROM journal_entries e
-                          LEFT JOIN journal_lines l ON l.journal_entry_id = e.id
-                         GROUP BY e.id
-                        HAVING COUNT(l.id) = 0
-                            OR COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'DEBIT'), 0)
-                               <> COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'CREDIT'), 0)
-                         ORDER BY e.id
-                        """).query(Long.class).list();
+        return jdbcClient
+                .sql(UNBALANCED_ENTRIES.formatted(""))
+                .query(Long.class)
+                .list();
     }
+
+    // 회계일 하루치. 일 마감 전에 본다
+    @Transactional(readOnly = true)
+    List<Long> findUnbalancedEntryIds(LocalDate accountingDate) {
+        return jdbcClient
+                .sql(UNBALANCED_ENTRIES.formatted("WHERE e.accounting_date = :date"))
+                .param("date", accountingDate)
+                .query(Long.class)
+                .list();
+    }
+
+    private static final String UNBALANCED_ENTRIES = """
+            SELECT e.id
+              FROM journal_entries e
+              LEFT JOIN journal_lines l ON l.journal_entry_id = e.id
+             %s
+             GROUP BY e.id
+            HAVING COUNT(l.id) = 0
+                OR COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'DEBIT'), 0)
+                   <> COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'CREDIT'), 0)
+             ORDER BY e.id
+            """;
 }
```

- 전표별 차대 검사 SQL을 한 곳에 두고, 전체(대사 작업)와 하루치(마감 전)가 같은 SQL을 쓴다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `DailyClosingTest` (새) | 1990년 영업일에서 거래해 다른 테스트의 커밋 데이터와 섞이지 않게 한다. 마감할 날짜(영업일 + 주말 회계일, 마지막 마감 다음부터), 평일 휴일 제외, 마감할 날이 없으면 빈 목록, 계정과목별 일계·계좌 마감 잔액과 다음 날 전일 잔액 연속, 거래가 뜸한 계좌·거래 없는 날, 취소한 날의 역분개, 그날 불균형 전표 찾기 |

## 재현 → 수정

- 테스트를 먼저 쓰고 `DailyClosing`이 없어 컴파일이 실패하는 것을 확인한 뒤 구현했다
- 변이(모두 되돌림)

| 변이 | 결과 |
|---|---|
| 계좌 전일 잔액을 0으로 | 3개 실패(전일 잔액 연속, 뜸한 계좌, 역분개) |
| 계정과목 정상 방향을 뒤집음 | 3개 실패 |
| 계좌 증감 부호를 뒤집음 | 4개 실패 |

## 검증

- `./gradlew check` 종료 코드 0, 테스트 479개 통과
- 서브 에이전트 리뷰(읽기 전용)
  - MUST FIX: 없음. 전일 잔액 연속, 정상 방향 부호, 역분개, 줄 없는 계정, 마감할 날이 없을 때(첫날 NULL), 같은 날 두 번 마감(PK)을 확인했다. `close()`의 세 문장은 서로 다른 스냅샷을 보지만 전환이 커밋된 뒤라 그날 전표가 더 생기지 않는다
  - SHOULD IMPROVE(반영)
    - 계정과목 일계가 계정마다 그 계정의 모든 줄을 읽었다 → 그날 줄을 계정과목별로 한 번 모은 뒤 계정과목표에 붙인다
    - `generate_series(DATE, DATE, INTERVAL)`은 timestamptz로 풀려 세션 시간대에 기댄다 → 정수 오프셋(`first_date + i`)
    - 하루치 불균형 전표 SQL이 `TrialBalance`와 겹쳤다 → `TrialBalance`로 옮겨 같은 SQL을 쓴다
    - 테스트: 휴일 제외·빈 목록 케이스 추가, 의미 없는 단언 제거, "마감 행을 커밋해 남기는 테스트가 없다"는 전제를 주석에 적음
  - ALTERNATIVE(반영): 계좌 증감 부호를 `'CREDIT'` 하드코딩 대신 계정과목표의 정상 방향으로
  - ALTERNATIVE(보류): `close()`를 REPEATABLE READ로 두면 세 문장이 같은 스냅샷을 본다. 전환 커밋 뒤에만 부르는 지금 구조에서는 필요 없다
  - DEFER
    - `journal_entries.accounting_date` 인덱스가 없어 하루 마감·날짜 고르기가 전표 전체를 훑는다. 밀린 날을 따라잡으면 일수만큼 곱해진다. 대량 데이터에서 `EXPLAIN ANALYZE`로 재고 인덱스(V23)를 넣는다
    - 마감 결과 대사(고객예금 일계 마감 잔액 = 계좌 마감 잔액 합계)
    - ③-b의 커밋 테스트가 마감 행을 남기지 않게 지운다(소유자 세션)
  - KEEP: `INSERT … SELECT`, 하루 한 트랜잭션, 마감 기록을 먼저 넣어 PK가 중복 마감을 맨 앞에서 막는 순서, `close()`에서 날짜를 다시 검사하지 않는 것(호출자 루프가 보장)

## 바뀐 파일

- `src/main/java/com/pocketbank/account/domain/DailyClosing.java` (새)
- `src/main/java/com/pocketbank/account/domain/TrialBalance.java`
- `src/test/java/com/pocketbank/account/domain/DailyClosingTest.java` (새)
- `docs/changes/11c-closing-3a.md`, `ROADMAP.md`

## 남은 작업

- ③-b 전환 작업에 연결: 전환 트랜잭션을 `BusinessCalendar.advanceTo()`로 옮기고, 작업이 전환 → 마감할 날짜마다(불균형 전표 확인 → 마감) 순서로 부른다. 불일치면 그날에서 멈추고 ERROR + Sentry. 앱 시작 때도 따라잡는다
- 미뤄 둔 것: 취소 기간을 회계일 기준으로, 레슨 정리 문서 `11c-closing.md`
