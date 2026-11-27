# 06. 이체 — 락 순서와 데드락

- 진행: ① 이체 전표 완료(커밋 전). ② 이체 서비스(락 순서·데드락), ③ 이체 HTTP API가 남았다
- 검증: `./gradlew check` 종료 코드 0, 테스트 148개 통과(① 기준)
- 테스트 코드는 이 문서에 싣지 않는다. 무엇을 확인하는지만 적는다
- 묶음별 diff는 `06-transfer-1.md`부터 있다

---

## 1. 한눈에 보기

| 단계 | 변경 | 이유 (한 줄) |
|---|---|---|
| ① | 이체 전표(차변 고객예금(보내는 계좌) / 대변 고객예금(받는 계좌)) + V7에서 `entry_type` CHECK에 `TRANSFER` 추가 | 은행 안에서 옮겨 간 돈을 전표 하나로 남겨, 두 계좌의 원장 잔액이 각각 계좌 잔액과 맞는다 |

---

## 2. 파일별 변경

### 2-1. 이체 전표와 V7 (①)

```java
// 은행 안에서 돈이 옮겨 갈 뿐이라 현금 줄이 없다. 보내는 고객예금(부채)이 줄어 차변, 받는 고객예금이 늘어 대변
static JournalEntryEntity transfer(long fromAccountId, long toAccountId, BigDecimal amount, Instant postedAt) {
    if (fromAccountId == toAccountId) {
        throw new IllegalArgumentException("transfer accounts must differ");
    }
    return of(EntryType.TRANSFER, postedAt, List.of(
            new Line(LedgerAccount.CUSTOMER_DEPOSIT, fromAccountId, Side.DEBIT, amount),
            new Line(LedgerAccount.CUSTOMER_DEPOSIT, toAccountId, Side.CREDIT, amount)));
}
```

- **예시:** A 계좌(잔액 1,000원)에서 B 계좌(잔액 0원)로 300원 이체.

  | 전표 | 차변 | 대변 |
  |---|---|---|
  | 이체 | 고객예금(A) 300 | 고객예금(B) 300 |

  고객예금은 부채라 대변이 늘어나는 쪽이다. A의 원장 잔액은 1,000 − 300 = 700원, B는 0 + 300 = 300원으로 각 계좌 잔액과 같다. 현금은 은행 밖으로 나가지도 들어오지도 않아 줄이 없다.
- **출금 + 입금 두 전표로 적지 않는 이유:** "A 출금(현금 대변) + B 입금(현금 차변)"으로 나누면 현금 계정에 실제로 없던 움직임이 남고, 두 전표 중 하나만 남는 실수가 생길 수 있다. 전표 하나여야 "이 이체는 차대가 맞다"를 V4 트리거가 한 번에 본다.
- **같은 계좌 이체:** 차대는 맞지만(300 = 300) 아무 일도 없는 전표가 남는다. 엔티티는 서버 불변식으로 `IllegalArgumentException`을 던진다. 고객 요청은 ② 서비스가 먼저 업무 오류로 거부할 예정이다(레슨 4 ①-d1의 기준: 고객 입력은 `BusinessException`, 서버 버그는 `IllegalArgumentException`).
- **V7:** 레슨 4 ②-b의 V6와 같은 방식이다. 적용된 마이그레이션은 고치지 않고 CHECK를 지운 뒤 `TRANSFER`를 넣어 다시 만든다. enum에만 넣으면 레슨 4에서 만든 "코드의 전표 종류는 모두 DB가 허용한다" 테스트가 바로 실패한다(이번에도 그렇게 잡혔다).

---

## 3. 재현 → 수정 기록

| 재현 (실패) | 수정 | 결과 |
|---|---|---|
| enum에 `TRANSFER`를 넣고 이체 전표를 저장하자 `ck_journal_entries_entry_type` 위반. enum ↔ DB 테스트도 실패(2개) | V7에서 CHECK를 `TRANSFER` 포함으로 다시 만듦 | 통과 |

---

## 4. 면접 예상 질문

**Q1. 계좌 이체는 원장에 어떻게 기록하나요?**
전표 하나에 두 줄로 적습니다. 차변 고객예금(보내는 계좌), 대변 고객예금(받는 계좌)입니다. 고객예금은 은행이 돌려줄 부채라, 보내는 쪽은 부채가 줄어 차변, 받는 쪽은 늘어 대변입니다. 돈이 은행 밖으로 나가지 않으니 현금 줄은 없습니다. 출금 전표와 입금 전표 두 개로 나누면 현금 계정에 실제로 없던 움직임이 남고, 한쪽만 남는 실수를 막기 어렵습니다.

**Q2. 전표 종류가 늘 때마다 CHECK 제약을 다시 만드는데, 더 나은 방법은?**
지금은 V3 → V6 → V7에서 `ck_journal_entries_entry_type`을 지우고 다시 만들었습니다. 계정과목을 V5에서 `ledger_accounts` 테이블 + 외래 키로 옮긴 것처럼, `entry_types` 참조 테이블을 두고 외래 키로 막으면 새 종류는 행 하나를 넣으면 됩니다. 종류마다 설명이나 "취소 가능 여부" 같은 속성도 함께 둘 수 있습니다. 종류가 세 개뿐이라 지금은 CHECK로 두고, 코드 enum과 DB가 어긋나면 테스트("코드의 전표 종류는 모두 DB가 허용한다")가 잡게 했습니다.
