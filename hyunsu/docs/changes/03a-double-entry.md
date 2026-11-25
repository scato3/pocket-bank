# 03a. 복식부기 — 전표와 차대 일치 (진행 중)

- 커밋: ①은 커밋 전
- 검증: `./gradlew check` 종료 코드 0, 테스트 87개 통과
- 테스트 코드는 이 문서에 싣지 않는다. 무엇을 확인하는지만 적는다
- 묶음별 diff는 `03a-double-entry-1.md`부터 있다

---

## 1. 한눈에 보기

| 단계 | 변경 | 이유 (한 줄) |
|---|---|---|
| ① | `V4__check_journal_entry_balanced.sql`: 커밋 직전에 전표마다 차변 합계 = 대변 합계를 검사하는 지연 제약 트리거 | 차대가 어긋난 전표는 장부 전체를 틀리게 만든다. 앱 버그·수동 SQL 실수도 DB가 마지막에 막는다 |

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

---

## 3. 재현 → 수정 기록

| 단계 | 재현 (실패) | 수정 후 |
|---|---|---|
| ① | 차변 1000 / 대변 900, 차변만 1줄, 줄 없는 헤더, 맞춘 뒤 금액 UPDATE, 실제 커밋 — 5개 모두 저장됨 | V4 추가 후 거부 |
| ① | 테스트에서 `SET CONSTRAINTS ... IMMEDIATE` 뒤 UPDATE·DELETE가 바로 검사되어 실패 | IMMEDIATE는 트랜잭션 끝까지 남는다. 검사 뒤 DEFERRED로 되돌림 |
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
