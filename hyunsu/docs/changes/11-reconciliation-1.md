# 레슨 11 · ① 대사 결과를 내부 id로

- 범위: 대사 쿼리(`LedgerReconciliation`)가 계좌번호 대신 `accounts.id`를 돌려준다. 작업·알림은 다음 묶음(②)
- 상태: 커밋 전
- 사용자 결정(레슨 11 설계)
  - 실행: `@Scheduled` 단독. 인스턴스가 여럿이 되면 ShedLock 등으로 한 곳만 돌게 하는 것은 DEFER
  - 알림: Sentry에는 불일치 건수만, 어느 계좌인지는 로그에
  - 주기: 하루 1번 새벽(cron은 설정값)

---

## 왜 id인가

불일치 계좌 목록은 로그에 남긴다. 계좌번호는 로그에 평문으로 남기지 않는다(`money-no-sensitive-log`). 마스킹(`100-****1357`)하면 운영자가 DB에서 그 계좌를 찾을 수 없다. 내부 id는 개인정보가 아니고, 운영자가 `WHERE id = …`로 바로 찾는다.

대사 쿼리를 쓰는 운영 코드는 다음 묶음의 작업 하나뿐이라, 반환값을 처음부터 id로 둔다. (id, 계좌번호) 둘 다 돌려주면 작업이 계좌번호를 받아 들고 다니게 되고, 실수로 로그에 찍힐 길이 생긴다.

## 운영 코드 diff

### LedgerReconciliation.java

```diff
@@ -6,6 +6,7 @@ import org.springframework.stereotype.Component;
 import org.springframework.transaction.annotation.Transactional;
 
 // 대사: 계좌 잔액(accounts.balance)과 원장에서 계산한 잔액이 어긋난 계좌를 찾는다
+// 결과는 로그·알림에 남기므로 계좌번호가 아니라 내부 id 로 돌려준다
 // SQL 인 이유: 계정과목표(ledger_accounts)는 엔티티가 없고, 부호 집계(CASE·HAVING)는 SQL 한 문장이 더 읽기 쉽다
 @Component
 class LedgerReconciliation {
@@ -19,9 +20,9 @@ class LedgerReconciliation {
     // LEFT JOIN: 원장 줄이 하나도 없는 계좌도 원장 잔액 0 으로 비교한다
     // 계정을 고객예금으로 좁힌다. 계좌를 가리키는 다른 계정(대출 등)이 생기면 그 줄이 섞인다
     @Transactional(readOnly = true)
-    List<String> findAccountsWithBalanceMismatch() {
+    List<Long> findMismatchedAccountIds() {
         return jdbcClient.sql("""
-                        SELECT a.account_number
+                        SELECT a.id
                           FROM accounts a
                           LEFT JOIN journal_lines l
                                  ON l.account_id = a.id AND l.ledger_account = 'CUSTOMER_DEPOSIT'
@@ -31,6 +32,6 @@ class LedgerReconciliation {
                                                                WHEN l.side IS NOT NULL THEN -l.amount
                                                           END), 0)
                          ORDER BY a.id
-                        """).query(String.class).list();
+                        """).query(Long.class).list();
     }
 }
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `LedgerReconciliationTest` | `원장_없이_잔액만_바뀐_계좌를_찾는다`를 id로 단언하게 먼저 바꿨다(재현: 메서드가 없어 컴파일 실패 → 구현 후 통과). 나머지 단언과 직접 쓰던 id 조회 SQL도 `idOf`로 |
| `TestAccounts` | `idOf(jdbcClient, accountNumber)` 추가(`balanceOf`·`statusOf` 옆) |
| `AccountConcurrencyTest`, `AccountCancelTest`, `AccountServiceTest` | `doesNotContain(계좌번호)` → `doesNotContain(idOf(jdbcClient, 계좌번호))`(기계적 치환, 10곳) |

## 검증

- `./gradlew check`: 종료 코드 0, 테스트 467개 모두 통과
- 서브 에이전트 검증(읽기 전용)
  - **MUST FIX**: 없음. 쿼리는 `SELECT a.id` + `GROUP BY a.id`라 집계 의미가 같고, 옛 메서드 이름은 남아 있지 않다
  - **SHOULD IMPROVE** → 모두 **반영**
    1. 처음에는 id를 계좌번호로 바꿔 읽는 테스트 헬퍼(`AccountFixtures.mismatchedAccountNumbers`)를 뒀다. 단언이 모두 `contains`/`doesNotContain`이라 `idOf`로 바로 쓰면 되고, 헬퍼의 `IN` 쿼리·빈 목록 분기·인자가 함께 사라진다 → 헬퍼를 지웠다
    2. 그 헬퍼 때문에 `AccountFixtures` 머리 주석의 "검증 대상인 호출에는 쓰지 않는다"를 지웠었다 → 헬퍼를 지우며 원래대로 되돌렸다(파일 변경 없음)
    3. 헬퍼 주석이 코드를 다시 적은 것 → 헬퍼와 함께 삭제
  - **KEEP**: 내부 id 반환(마스킹한 번호로는 계좌를 못 찾고, (id, 계좌번호) record는 `toString`·로그로 번호가 샐 길을 다시 연다), `idOf`의 위치, 새 클래스 주석(보안 함정 한 줄)
  - **DEFER**: 운영자가 로그의 id로 계좌를 찾는 절차는 ②에서 정한다
- 반영 뒤 `./gradlew check` 다시: 종료 코드 0, 467개 통과

## 바뀐 파일

- `src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java`
- 테스트: `TestAccounts`, `LedgerReconciliationTest`, `AccountConcurrencyTest`, `AccountCancelTest`, `AccountServiceTest`
- `ROADMAP.md`, `docs/changes/11-reconciliation-1.md`(새 파일)

## 남은 작업

- ② 대사 작업: `@Scheduled`(하루 1번 새벽), 불일치가 있으면 Sentry에 건수, 로그에 id 목록
