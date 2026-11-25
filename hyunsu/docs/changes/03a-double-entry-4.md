# 레슨 3a · ④ 원장 ↔ 잔액 대사

- 범위: 계좌마다 원장 잔액과 계좌 잔액을 비교해 어긋난 계좌를 찾는 조회. 레슨 3a 완료
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 107개 통과

---

## 1. `src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java` (새 파일)

```diff
+package com.pocketbank.account.domain;
+
+import java.util.List;
+import org.springframework.jdbc.core.simple.JdbcClient;
+import org.springframework.stereotype.Component;
+import org.springframework.transaction.annotation.Transactional;
+
+// 계좌 잔액(accounts.balance)과 원장에서 계산한 잔액을 비교한다. 잔액은 계좌 행에 따로 두므로(레슨 3 원장 정책) 둘이 어긋나면
+// 원장 없이 잔액만 바뀌었거나, 잔액 반영 없이 원장만 남은 것이다. 정기 대사(레슨 11)에서 쓸 예정이다
+// 고객예금 줄은 모두 계좌를 가리키므로(V3 CHECK) 계좌마다 맞으면 고객예금 계정 전체 잔액 = 계좌 잔액 합계도 맞는다
+@Component
+class LedgerReconciliation {
+
+    private final JdbcClient jdbcClient;
+
+    LedgerReconciliation(JdbcClient jdbcClient) {
+        this.jdbcClient = jdbcClient;
+    }
+
+    // 원장 잔액의 부호 규칙은 V5 의 normal_side 주석 참고
+    // LEFT JOIN: 원장 줄이 하나도 없는 계좌도 원장 잔액 0 으로 비교한다
+    // 계정을 고객예금으로 좁힌다. 계좌를 가리키는 다른 계정(대출 등)이 생기면 그 줄이 섞인다
+    @Transactional(readOnly = true)
+    List<String> findAccountsWithBalanceMismatch() {
+        return jdbcClient.sql("""
+                        SELECT a.account_number
+                          FROM accounts a
+                          LEFT JOIN journal_lines l
+                                 ON l.account_id = a.id AND l.ledger_account = 'CUSTOMER_DEPOSIT'
+                          LEFT JOIN ledger_accounts la ON la.code = l.ledger_account
+                         GROUP BY a.id, a.account_number, a.balance
+                        HAVING a.balance <> COALESCE(SUM(CASE WHEN l.side = la.normal_side THEN l.amount
+                                                               WHEN l.side IS NOT NULL THEN -l.amount
+                                                          END), 0)
+                         ORDER BY a.id
+                        """).query(String.class).list();
+    }
+}
```

- 원장 잔액 = 정상 방향 줄 합계 − 반대 방향 줄 합계. 고객예금은 대변 − 차변이다(V5 `normal_side`)
- 원장 줄이 없는 계좌는 `WHEN l.side IS NOT NULL`에 걸리지 않아 합계가 NULL → `COALESCE` 0으로 비교한다
- 읽기만 하므로 `readOnly = true`
- 고치지 않고 찾기만 한다. 고치는 것은 원장에 정정 전표를 넣는 일이다

## 2. `ROADMAP.md`, `docs/changes/03a-double-entry.md`

- ROADMAP: ④ ✅, 3a ✅, 현재 위치 갱신(다음은 4번 출금). ④ 항목에 "레슨 11에서 결과를 로그에 남기면 계좌번호를 가린다" 기록
- 레슨 정리 문서: 한눈에 보기, 2-4, 재현 → 수정, Q9

---

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `LedgerReconciliationTest.java` (새 파일) | 입금만 한 계좌 둘(여러 번 입금)은 어긋나지 않는다 | 정상 흐름에서 거짓 경보가 없는지 |
| `LedgerReconciliationTest.java` | 거래 없는 잔액 0 계좌는 맞는다 | 원장 줄이 없을 때 0으로 계산 |
| `LedgerReconciliationTest.java` | 원장 없이 잔액만 5000으로 바꾼 계좌를 찾는다 | LEFT JOIN이 필요한 경우 |
| `LedgerReconciliationTest.java` | 잔액이 원장보다 1원 많은 계좌, 1원 적은 계좌를 둘 다 찾는다 | 양방향 |
| `LedgerReconciliationTest.java` | 1000 입금 + 고객예금 차변 300 전표 + 잔액 700이면 맞는다 | 반대 방향 줄을 빼는지(출금 대비) |

대사는 DB의 모든 계좌를 보므로, 공유 컨테이너의 다른 데이터에 흔들리지 않게 테스트가 만든 계좌만 단언한다.

## 재현 → 통과

- 테스트 먼저 작성: `LedgerReconciliation`이 없어 컴파일 실패 → 조회 추가 후 통과
- 뮤테이션(각각 되돌림): LEFT JOIN → JOIN이면 "원장 없이 잔액만" 테스트 실패 / 방향 무시(모두 더함)면 차변 300 테스트 실패 / 방향 반대면 입금 테스트와 차변 테스트 실패
- 검증 지적 반영 뒤 같은 뮤테이션을 다시 돌려 여전히 잡히는 것을 확인

## 서브 에이전트 검증

NULL 처리 결과, GROUP BY·ORDER BY 유효성, 한 문장 스냅샷이라 입금과 동시에 돌아도 일관된다는 점, "계좌별 일치 ⇒ 전체 일치" 논증, flush 위치(JDBC 조회는 Hibernate 자동 flush를 일으키지 않는다)가 확인됐다. must-fix는 없었다.

| # | 지적 | 반영 |
|---|---|---|
| 1 | should-fix: 고객예금 줄만 세는 근거가 V3 CHECK뿐. 계좌를 쓰는 다른 계정이 생기면 섞인다 | JOIN 조건에 `l.ledger_account = 'CUSTOMER_DEPOSIT'` 추가 |
| 2 | should-fix: "레슨 11이 이 조회를 쓴다"는 계획 | "쓸 예정이다"로 고침 |
| 3 | should-fix(후속): 결과 계좌번호를 배치가 로그에 남길 위험 | ROADMAP ④에 기록 |
| 4 | nit: 원장 줄 없는 계좌가 ELSE를 타서 우연히 맞는다 | `WHEN l.side IS NOT NULL`로 명시 |
| 5 | nit: 어긋남의 한쪽 방향만 설명 | "원장 없이 잔액만 / 잔액 반영 없이 원장만" 둘 다 적음 |
| 6 | nit: 부호 규칙 설명이 V5와 중복 | V5 참고로 줄임 |
| 7 | nit: 테스트의 출금 전표 종류가 DEPOSIT | 이유(아직 DEPOSIT만 허용) 주석 추가 |
| 8 | nit: package-private이라 다른 패키지 배치가 못 부른다 | 변경 없음. 레슨 11에서 정문에 열지 정한다 |

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/03a-double-entry.md
?? docs/changes/03a-double-entry-4.md
?? src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java
?? src/test/java/com/pocketbank/account/domain/LedgerReconciliationTest.java
```

## 남은 작업

- 레슨 4 출금: 잔액 부족, `BusinessException` + `ProblemDetail`, 출금 전표(차변 고객예금 / 대변 현금)
