# 03a. 복식부기 — 전표와 차대 일치

- 커밋: `ab7f249`(①), `63e3a6f`(②), `4104904`(③), ④는 커밋 전
- 검증: `./gradlew check` 종료 코드 0, 테스트 107개 통과
- 테스트 코드는 이 문서에 싣지 않는다. 무엇을 확인하는지만 적는다
- 묶음별 diff는 `03a-double-entry-1.md`부터 있다

---

## 1. 한눈에 보기

| 단계 | 변경 | 이유 (한 줄) |
|---|---|---|
| ① | `V4__check_journal_entry_balanced.sql`: 커밋 직전에 전표마다 차변 합계 = 대변 합계를 검사하는 지연 제약 트리거 | 차대가 어긋난 전표는 장부 전체를 틀리게 만든다. 앱 버그·수동 SQL 실수도 DB가 마지막에 막는다 |
| ② | `V5__create_ledger_accounts.sql`: 계정과목표 `ledger_accounts`(종류·정상 잔액 방향) + 분개 줄 외래 키 | 계정을 늘릴 때 CHECK를 다시 만들지 않고 행을 넣는다. 계정 잔액을 어느 방향으로 계산할지 DB가 안다 |
| ③ | `JournalEntryEntity.of` + `Line` 검증 | 어긋난 전표를 만드는 순간 거부한다. 출금·이체 전표도 같은 길로 만든다 |
| ④ | `LedgerReconciliation.findAccountsWithBalanceMismatch` | 계좌 잔액이 원장과 다른 계좌를 찾는다. 잔액을 계좌 행에 따로 두는 설계의 안전장치 |

차대가 어긋난 전표의 예 (DB가 거부한다):

```
journal_entries  id=5, DEPOSIT
journal_lines    entry=5, CASH,             DEBIT,  1000
                 entry=5, CUSTOMER_DEPOSIT, CREDIT,  900   ← 100원이 어디서 왔는지 장부에 없다
```

---

## 2. 파일별 변경

### 2-1. `V4__check_journal_entry_balanced.sql` — DB 차대 일치 (①)

```sql
CREATE CONSTRAINT TRIGGER ck_journal_entry_balanced_lines
    AFTER INSERT OR UPDATE OR DELETE ON journal_lines
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_journal_entry_balanced_trigger();
```

- **왜 CHECK가 아니라 트리거인가:** CHECK는 한 행만 본다. "이 전표의 줄을 모두 더하면 같아야 한다"는 여러 행에 걸친 규칙이다
- **왜 커밋 직전(지연)인가:** 헤더를 넣고, 차변 줄을 넣고, 대변 줄을 넣는다. 첫 줄을 넣은 순간에는 항상 어긋나 있다. 즉시 검사하면 정상 입금도 첫 문장에서 실패한다(뮤테이션: 테스트 17개 전부 실패)
- **줄 0개도 거부:** 줄이 없으면 차변·대변이 둘 다 0이라 합계 비교만으로는 통과한다. 헤더에도 트리거를 건 이유다
- **전표까지 지웠으면 건너뜀:** 테스트 정리는 줄 → 전표 순서로 지운다. 줄만 지운 시점에는 빈 전표지만, 커밋 때 전표도 없으면 검사할 것이 없다
- **막지 못하는 것:** `TRUNCATE`(행 트리거가 돌지 않는다), 테이블 소유자의 `DISABLE TRIGGER`. 의도적 우회는 DB 권한으로 막는다(레슨 후반)
- **알고 넘어가는 것:** 같은 전표의 줄을 두 트랜잭션이 동시에 지우면 각자 남은 줄만 보고 통과해 빈 전표가 남을 수 있다. 원장은 추가만 하고 앱은 줄을 지우지 않아 현실적인 위험은 아니다

### 2-2. `V5__create_ledger_accounts.sql` — 계정과목표 (②)

```
code              name      account_type  normal_side
CASH              현금      ASSET         DEBIT
CUSTOMER_DEPOSIT  고객예금  LIABILITY     CREDIT
```

- **계정 종류 다섯 가지:** 자산·부채·자본·수익·비용. 자산·비용은 차변에서, 부채·자본·수익은 대변에서 늘어난다
- **정상 잔액 방향:** 계정 잔액 = 정상 방향 합계 − 반대 방향 합계. 고객예금이면 대변 − 차변이다. ④ 대사가 이 값을 쓴다
- **왜 방향을 종류에서 계산하지 않나:** 대손충당금처럼 자산을 깎는 차감 계정은 자산인데 대변이 정상이다. 테스트로 이런 계정을 만들 수 있음을 확인한다
- **코드와 DB 동기화:** Java `LedgerAccount` enum과 `ledger_accounts` 행이 같은지 테스트가 비교한다(enum에만 값을 넣으면 실패함을 확인)
- **운영 규모라면:** `ADD FOREIGN KEY`는 테이블 전체를 검증하는 동안 쓰기를 막는다. 큰 테이블은 `NOT VALID`로 추가한 뒤 `VALIDATE CONSTRAINT`를 따로, 인덱스는 `CREATE INDEX CONCURRENTLY`로 만든다
- **미뤄 둔 것:** V3의 "고객예금 줄에만 계좌" CHECK는 아직 계정 코드를 직접 적는다(두 번째 보조원장 계정이 생길 때 옮긴다). 계정과목 행의 방향·종류 변경은 아직 막지 않는다

### 2-3. `JournalEntryEntity.of` · `Line` — Java 차대 검증 (③)

```java
static JournalEntryEntity deposit(long accountId, BigDecimal amount, Instant postedAt) {
    return of(EntryType.DEPOSIT, postedAt, List.of(
            new Line(LedgerAccount.CASH, null, Side.DEBIT, amount),
            new Line(LedgerAccount.CUSTOMER_DEPOSIT, accountId, Side.CREDIT, amount)));
}

static JournalEntryEntity of(EntryType entryType, Instant postedAt, List<Line> lines) {
    ...
    requireBalanced(lines);   // 줄이 있고, 차변 합계.compareTo(대변 합계) == 0
    ...
}
```

- **두 층으로 나눴다:** 줄 하나의 규칙(계정·방향 필수, 고객예금 줄에만 계좌, 금액은 양수·원 단위)은 `Line`을 만들 때, 여러 줄에 걸친 규칙(차대 일치)은 `of`에서 본다. DB의 V3 CHECK·V4 트리거와 같은 나눔이다
- **왜 DB 검사가 있는데 Java에서도 하나:** DB 위반은 커밋 때 `DataIntegrityViolationException`으로 터진다(JPA 경로에서 확인). 원인 찾기가 어렵고 오류 처리에서 예상 못 한 오류(5xx)로 섞인다. Java에서 먼저 막으면 어느 전표가 왜 틀렸는지 바로 알 수 있다
- **원 단위 검사가 왜 전표에도 필요한가:** 100.5원 줄을 양쪽에 넣으면 차대가 맞아 트리거도 통과하고, DB가 둘 다 101로 반올림해 저장한다. 고객이 낸 돈과 장부가 조용히 달라진다(서브 에이전트 지적, 테스트로 재현)
- **`compareTo`인 이유:** `equals`는 scale까지 비교해 1000과 1000.0을 다르다고 본다(뮤테이션으로 확인)

### 2-4. `LedgerReconciliation` — 원장 ↔ 잔액 대사 (④)

```sql
SELECT a.account_number
  FROM accounts a
  LEFT JOIN journal_lines l ON l.account_id = a.id AND l.ledger_account = 'CUSTOMER_DEPOSIT'
  LEFT JOIN ledger_accounts la ON la.code = l.ledger_account
 GROUP BY a.id, a.account_number, a.balance
HAVING a.balance <> COALESCE(SUM(CASE WHEN l.side = la.normal_side THEN l.amount
                                       WHEN l.side IS NOT NULL THEN -l.amount END), 0)
```

- **실제 예:** 1,000원 입금 뒤 누가 SQL로 잔액을 1,001원으로 바꿨다 → 원장 잔액 1,000 ≠ 계좌 잔액 1,001 → 이 계좌가 나온다
- **왜 필요한가:** 잔액을 계좌 행에 따로 두면(출금 때 락으로 지키기 쉽다) 원장과 어긋날 수 있다. 이 조회가 어긋난 계좌를 찾는다. 은행은 이런 대사를 매일 돌린다(레슨 11)
- **정상 방향 사용:** 고객예금은 대변이 정상이라 대변 줄은 더하고 차변 줄(출금)은 뺀다. ②의 `normal_side`를 처음 쓰는 곳이다
- **LEFT JOIN:** 원장 줄이 하나도 없는데 잔액만 있는 계좌도 찾아야 한다
- **계좌별 ⇒ 전체:** 고객예금 줄은 모두 계좌를 가리키므로 계좌마다 맞으면 고객예금 계정 전체 잔액 = 계좌 잔액 합계다
- **나중에 볼 것:** 데이터가 많아지면 전체 스캔이 무겁다(기준 시각, 증분 처리). 결과 계좌번호를 로그에 남길 때는 가린다

---

## 3. 재현 → 수정 기록

| 단계 | 재현 (실패) | 수정 후 |
|---|---|---|
| ① | 차변 1000 / 대변 900, 차변만 1줄, 줄 없는 헤더, 맞춘 뒤 금액 UPDATE, 실제 커밋 — 5개 모두 저장됨 | V4 추가 후 거부 |
| ① | 테스트에서 `SET CONSTRAINTS ... IMMEDIATE` 뒤 UPDATE·DELETE가 바로 검사되어 실패 | IMMEDIATE는 트랜잭션 끝까지 남는다. 검사 뒤 DEFERRED로 되돌림 |
| ② | 테스트 먼저 작성: `ledger_accounts`가 없어 6개 실패 | V5 추가 후 통과 |
| ② | enum에만 `FEE_INCOME` 추가: 코드·DB 비교 테스트 실패 | 되돌림 |
| ③ | 검증 없는 `of`: 어긋난·빈·한쪽만·0 이하 섞인 줄로 전표가 만들어짐(4개 실패) | `requireBalanced` 추가 |
| ③ | `compareTo` → `equals`: 처음 테스트 값 `1.0E+3`으로는 통과(0에 더하면 scale 0) | 테스트 값을 `1000.0`으로 바꾸자 실패. 되돌림 |
| ③ | 검증 지적: 100.5 양쪽, 고객예금 줄 계좌 없음, null 계정·방향, null 전표 종류 → 전표가 만들어짐(4개 실패) | `Line` 생성자와 `of`에 검사 추가 |
| ③ | JPA 트랜잭션에서 트리거 위반 | 커밋 때 `DataIntegrityViolationException`, SQLState 23514 |
| ④ | 테스트 먼저 작성: `LedgerReconciliation`이 없어 컴파일 실패 | 조회 추가 후 통과 |
| ④ | LEFT JOIN → JOIN / 방향 무시 / 방향 반대 | 각각 해당 테스트 실패. 되돌림 |
| ① | 트리거 부분을 하나씩 제거(줄 0개 조건, 전표 삭제 가드, DEFERRABLE, 헤더 트리거, UPDATE 감시) | 매번 해당 테스트가 실패. 되돌림 |

---

## 4. 면접 예상 질문

**Q1. 복식부기에서 차변 합계와 대변 합계는 왜 같아야 하나요?**
모든 거래는 두 면이 있다. 돈이 들어온 곳(차변)과 그 돈의 출처·의무(대변)다. 고객 1,000원 입금은 현금 1,000원 증가(차변)와 고객에게 갚을 빚 1,000원 증가(대변)다. 합이 다르면 어느 쪽이 틀렸든 장부 어딘가에 설명할 수 없는 돈이 생긴다.

**Q2. 여러 행에 걸친 규칙을 DB에서 어떻게 강제하나요?**
CHECK는 한 행만 본다. PostgreSQL에서는 제약 트리거(`CREATE CONSTRAINT TRIGGER`)로 관련 행을 다시 집계해 검사한다. 한 거래가 여러 문장으로 저장되면 `DEFERRABLE INITIALLY DEFERRED`로 커밋 직전에 검사한다.

**Q3. 지연 제약을 테스트하려면 어떻게 하나요?**
`@JdbcTest`·`@DataJpaTest`는 테스트가 끝나면 롤백해서 커밋 시점 검사가 돌지 않는다. `SET CONSTRAINTS 이름 IMMEDIATE`로 검사 시점을 당겨 확인하고, 실제 커밋 경로는 테스트 트랜잭션을 끄고(`NOT_SUPPORTED`) `TransactionTemplate`으로 커밋해 하나 확인한다. `IMMEDIATE`는 트랜잭션 끝까지 남으므로 확인 뒤 `DEFERRED`로 되돌린다.

**Q4. 앱에서 검증하면 되는데 DB에도 두는 이유는요?**
앱 검증은 앱을 거친 쓰기만 막는다. 다른 서비스, 배치, 운영자의 수동 SQL, 앱의 새 버그는 DB에서만 막을 수 있다. 원장처럼 틀리면 되돌리기 어려운 데이터는 DB 제약을 마지막 방어선으로 둔다.

**Q5. 계정과목을 enum(코드)과 테이블(DB) 중 어디에 두나요?**
둘 다 둘 수 있다. 테이블에 두면 외래 키로 잘못된 계정을 막고, 계정 종류·정상 방향 같은 속성을 SQL 집계(대사·재무제표)에 바로 쓸 수 있다. 코드에서 특정 계정을 이름으로 불러야 하면 enum도 둔다. 둘을 함께 두면 한쪽만 고치는 실수가 생기므로 같은지 비교하는 테스트를 둔다.

**Q6. 정상 잔액 방향(normal balance)이 뭔가요?**
계정 잔액이 늘어나는 쪽이다. 자산·비용은 차변, 부채·자본·수익은 대변이다. 계정 잔액은 정상 방향 합계에서 반대 방향 합계를 뺀다. 은행의 고객예금은 부채라서 대변 − 차변이 고객에게 돌려줄 돈이다.

**Q7. 같은 규칙을 Java와 DB 양쪽에 두면 중복 아닌가요?**
역할이 다르다. Java 검증은 잘못된 전표를 만드는 순간 이유와 함께 거부해 개발자와 오류 응답에 쓸모 있는 정보를 준다. DB 제약은 앱을 거치지 않는 쓰기(배치, 수동 SQL, 다른 서비스)까지 막는 마지막 방어선이다. 대신 둘이 어긋나지 않게 같은 경우를 양쪽 테스트로 확인한다.

**Q8. 지연 제약에 걸리면 JPA에서는 언제, 어떤 예외가 나나요?**
`flush` 때가 아니라 커밋할 때다. 이 프로젝트(Spring Boot 4.1, Hibernate)에서는 `DataIntegrityViolationException`("Unable to commit against JDBC Connection")으로 나오고, 원인 예외의 SQLState는 23514(check_violation)다. 서비스 메서드 안의 try-catch로는 잡을 수 없고 트랜잭션 경계 밖에서 받게 된다.

**Q9. 잔액을 계좌 행에 두면서 원장과 맞는지는 어떻게 보장하나요?**
쓰기 쪽에서는 잔액 변경과 원장 저장을 한 트랜잭션에 묶는다(레슨 3). 그래도 수동 SQL, 버그, 부분 장애로 어긋날 수 있으니 읽기 쪽에서 정기적으로 대사한다. 계좌마다 "정상 방향 합계 − 반대 방향 합계"를 계산해 계좌 잔액과 비교하고, 다른 계좌를 찾아 원인을 조사한다. 대사는 고치지 않고 찾기만 한다. 고치는 것은 원장에 정정 전표를 넣는 일이다.
