# 레슨 11a · ① 시산표 조회

- 범위: 계정과목별 시산표와 전표별 차대 검사 쿼리. 대사 작업 연결과 Sentry 알림은 ②
- 상태: 커밋 전
- 사용자 결정
  - 시산표 검사는 기존 `ReconciliationJob`에 붙이고 스케줄·공통 오류 처리기를 재사용한다(②)
  - 트리거 우회는 테스트 전용 관리자(소유자) 세션에서만 한다
  - 시산표는 계정과목별 차변 합계·대변 합계·정상 방향 잔액을 돌려준다
  - 불균형 전표 조회는 전체 합계 불일치를 조건으로 두지 않는다. 합계가 맞아도 전표 오류끼리 상쇄될 수 있다
  - Sentry에는 불균형 건수만, 로그에는 전표 id 목록(②)
  - 별도 스케줄러·API·마이그레이션·자동 복구는 만들지 않는다

---

## 무엇을 막나

전표마다 차변 = 대변은 이미 V4 지연 트리거가 커밋 때 막는다. 시산표는 그 트리거를 거치지 않고 들어온 데이터(superuser의 `session_replication_role = replica`, 소유자의 `DISABLE TRIGGER`, 백업 복원·데이터 이관)를 사후에 찾는 점검이다.

| 상황 | 시산표 전체 합계 | 전표별 검사 |
|---|---|---|
| 차변만 있는 전표 1건(현금 100) | 차변이 100 많다 → 불일치 | 그 전표 id |
| 차변만 100인 전표 + 대변만 100인 전표 | 맞는다(상쇄) | 두 전표 id 모두 |
| 줄 없는 전표 | 영향 없음 | 그 전표 id |

## 운영 코드 diff

`TrialBalance`는 새 파일이다.

- `compute()`: 계정과목표에서 시작해 계정마다 차변·대변 합계를 내고, `normal_side`로 잔액 부호를 정한다(현금은 차변 − 대변, 고객예금은 대변 − 차변). 한 문장이라 실행 중 들어온 전표가 반쯤 보이지 않는다
- `Sheet.balanced()`: 전체 차변 합계와 대변 합계를 `compareTo`로 비교한다
- `findUnbalancedEntryIds()`: V4 트리거와 같은 판정(줄 0개, 또는 차변 ≠ 대변)을 원장 전체에 적용한다

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/TrialBalance.java b/hyunsu/src/main/java/com/pocketbank/account/domain/TrialBalance.java
new file mode 100644
index 0000000..6e695d5
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/TrialBalance.java
@@ -0,0 +1,70 @@
+package com.pocketbank.account.domain;
+
+import java.math.BigDecimal;
+import java.util.List;
+import org.springframework.jdbc.core.simple.JdbcClient;
+import org.springframework.stereotype.Component;
+import org.springframework.transaction.annotation.Transactional;
+
+// 시산표: 계정과목마다 차변 합계·대변 합계·정상 방향 잔액을 내고, 모든 계정의 차변 합계 = 대변 합계인지 본다
+// SQL 인 이유: 계정과목표(ledger_accounts)는 엔티티가 없고, 계정별·전표별 집계는 SQL 한 문장이 더 읽기 쉽다
+@Component
+class TrialBalance {
+
+    private final JdbcClient jdbcClient;
+
+    TrialBalance(JdbcClient jdbcClient) {
+        this.jdbcClient = jdbcClient;
+    }
+
+    record Row(String ledgerAccount, BigDecimal debit, BigDecimal credit, BigDecimal balance) {}
+
+    record Sheet(List<Row> rows) {
+
+        BigDecimal totalDebit() {
+            return rows.stream().map(Row::debit).reduce(BigDecimal.ZERO, BigDecimal::add);
+        }
+
+        BigDecimal totalCredit() {
+            return rows.stream().map(Row::credit).reduce(BigDecimal.ZERO, BigDecimal::add);
+        }
+
+        boolean balanced() {
+            return totalDebit().compareTo(totalCredit()) == 0;
+        }
+    }
+
+    // 계정과목표에서 시작한다. 줄이 없는 계정도 0 으로 나온다
+    @Transactional(readOnly = true)
+    Sheet compute() {
+        return new Sheet(jdbcClient.sql("""
+                        SELECT la.code AS ledger_account, t.debit, t.credit,
+                               CASE la.normal_side WHEN 'DEBIT' THEN t.debit - t.credit
+                                                   ELSE t.credit - t.debit END AS balance
+                          FROM ledger_accounts la
+                          CROSS JOIN LATERAL (
+                                SELECT COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'DEBIT'), 0) AS debit,
+                                       COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'CREDIT'), 0) AS credit
+                                  FROM journal_lines l
+                                 WHERE l.ledger_account = la.code
+                          ) t
+                         ORDER BY la.code
+                        """).query(Row.class).list());
+    }
+
+    // 전체 합계가 맞아도 두 전표의 오류가 서로 상쇄될 수 있어, 합계와 상관없이 전표마다 본다
+    // 줄이 없는 전표는 차변·대변이 둘 다 0 이라 줄 수도 함께 본다
+    @Transactional(readOnly = true)
+    List<Long> findUnbalancedEntryIds() {
+        return jdbcClient.sql("""
+                        SELECT e.id
+                          FROM journal_entries e
+                          LEFT JOIN journal_lines l ON l.journal_entry_id = e.id
+                         GROUP BY e.id
+                        HAVING COUNT(l.id) = 0
+                            OR COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'DEBIT'), 0)
+                               <> COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'CREDIT'), 0)
+                         ORDER BY e.id
+                        """).query(Long.class).list();
+    }
+}
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `TrialBalanceTest`(새 파일) | 입금 1건 전후 차이로 현금(차변 +1000, 잔액 +1000)·고객예금(대변 +1000, 잔액 +1000)과 전체 균형 확인. 소유자 세션에서 트리거를 끄고 넣은 불균형 전표로 불일치 차액 100·전표 id, 상쇄되는 두 전표, 줄 없는 전표 확인. 주입한 전표는 테스트마다 지우고 불균형 전표가 남지 않았는지 단언 |
| `AccountDomainTestConfig` | `TrialBalance.class` 등록 |

## 재현 → 수정

| 테스트 | 수정 전 | 수정 후 |
|---|---|---|
| `TrialBalanceTest` 4개 | `TrialBalance`가 없어 컴파일 실패 | 통과 |
| 변이: 줄 수 검사 제거(`HAVING FALSE`) | — | 1개 실패(줄 없는 전표) |
| 변이: 정상 방향 무시(모든 계정을 대변 − 차변) | — | 1개 실패(계정별 잔액) |

변이는 확인 뒤 원래 코드로 되돌렸다.

## 검증

- `./gradlew check` 종료 코드 0, 테스트 475개 통과. 첫 실행은 `spotlessJavaCheck`(테스트 파일 줄바꿈)로 실패해 `spotlessApply` 후 다시 돌렸다
- 서브 에이전트 리뷰(읽기 전용)
  - MUST FIX: 없음
  - SHOULD IMPROVE
    - 트리거 우회 헬퍼와 그 주석이 `TestAccounts.delete`와 겹친다 → 반복 주석은 지웠다. 헬퍼를 `TestAccounts`로 합치는 건 코드 파일 수 제한(2~3개) 때문에 다음 테스트 정리로 미룬다
    - `@AfterEach`의 삭제 건수를 쓰지 않는다 → 전역 단언(불균형 전표 없음)이 다른 누수까지 잡아 더 강하므로 그대로 둔다
  - ALTERNATIVE: `Row` record 비교는 `BigDecimal.equals`(scale 포함)다. 합계가 모두 scale 0이라 통과하고, 깨지면 실패로 드러나 유지. `CROSS JOIN LATERAL` 대신 `LEFT JOIN … GROUP BY`도 결과가 같다
  - DEFER: 원장 전체 스캔(11c 증분), ②에서 불균형 id 목록이 클 때 로그 길이, "줄 없는 계정도 0" 테스트(계정이 둘뿐이라 가치 낮음)
  - KEEP: SQL 정합성(NULL·줄 없는 전표·부호), `query(Row.class)` 매핑, `readOnly`, 테스트 격리(병렬 실행 없음, 주입 줄은 계좌를 가리키지 않아 계좌 대사에 안 섞임)

## 바뀐 파일

- `src/main/java/com/pocketbank/account/domain/TrialBalance.java` (새 파일)
- `src/test/java/com/pocketbank/account/domain/TrialBalanceTest.java` (새 파일)
- `src/test/java/com/pocketbank/account/domain/AccountDomainTestConfig.java`
- `docs/changes/11a-trial-balance-1.md`, `ROADMAP.md`

## 남은 작업

- ② `ReconciliationJob`에 시산표 검사를 붙이고(시산표 → 계좌 대사 순), 불균형이면 Sentry에 건수만·로그에 전표 id 목록
- 레슨 정리 문서 `11a-trial-balance.md`
