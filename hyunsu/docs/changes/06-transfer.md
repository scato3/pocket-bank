# 06. 이체 — 락 순서와 데드락

- 진행: ①(`798f2e8`), ②(`7d317bb`) 커밋. ③ 이체 HTTP API 완료(커밋 전). 레슨 6 완료
- 검증: `./gradlew check` 종료 코드 0, 테스트 166개 통과(③ 기준)
- 테스트 코드는 이 문서에 싣지 않는다. 무엇을 확인하는지만 적는다
- 묶음별 diff는 `06-transfer-1.md`부터 있다

---

## 1. 한눈에 보기

| 단계 | 변경 | 이유 (한 줄) |
|---|---|---|
| ① | 이체 전표(차변 고객예금(보내는 계좌) / 대변 고객예금(받는 계좌)) + V7에서 `entry_type` CHECK에 `TRANSFER` 추가 | 은행 안에서 옮겨 간 돈을 전표 하나로 남겨, 두 계좌의 원장 잔액이 각각 계좌 잔액과 맞는다 |
| ② | `AccountService.transfer`: 두 계좌를 요청 방향이 아니라 계좌번호 순서로 잠근다. 같은 계좌 이체는 400 `SAME_ACCOUNT_TRANSFER` | A→B와 B→A가 동시에 와도 서로를 기다리는 원이 생기지 않아 데드락이 없다 |
| ③ | `POST /api/accounts/{accountNumber}/transfers`, 응답은 보내는 계좌의 결과만 | 프론트가 이체 결과(줄어든 잔액)와 실패 이유(`code`)를 받고, 받는 사람의 정보는 나가지 않는다 |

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
- **같은 계좌 이체:** 차대는 맞지만(300 = 300) 아무 일도 없는 전표가 남는다. 엔티티는 서버 불변식으로 `IllegalArgumentException`을 던진다. 고객 요청은 ② 서비스가 먼저 400 `SAME_ACCOUNT_TRANSFER`로 거부한다(레슨 4 ①-d1의 기준: 고객 입력은 `BusinessException`, 서버 버그는 `IllegalArgumentException`).
- **V7:** 레슨 4 ②-b의 V6와 같은 방식이다. 적용된 마이그레이션은 고치지 않고 CHECK를 지운 뒤 `TRANSFER`를 넣어 다시 만든다. enum에만 넣으면 레슨 4에서 만든 "코드의 전표 종류는 모두 DB가 허용한다" 테스트가 바로 실패한다(이번에도 그렇게 잡혔다).


### 2-2. `AccountService.transfer` — 락 순서 (②)

```java
@Transactional
public AccountResult transfer(String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
    if (fromAccountNumber.equals(toAccountNumber)) {
        throw new BusinessException(ErrorCode.SAME_ACCOUNT_TRANSFER);
    }
    boolean senderFirst = fromAccountNumber.compareTo(toAccountNumber) < 0;
    AccountEntity first = lockAccount(senderFirst ? fromAccountNumber : toAccountNumber);
    AccountEntity second = lockAccount(senderFirst ? toAccountNumber : fromAccountNumber);
    AccountEntity sender = senderFirst ? first : second;
    AccountEntity receiver = senderFirst ? second : first;
    BigDecimal won = sender.withdraw(amount);
    receiver.deposit(won);
    journalEntryRepository.save(JournalEntryEntity.transfer(sender.getId(), receiver.getId(), won, Instant.now(clock)));
    return toResult(sender);
}
```

**요청 방향대로 잠그면 (데드락)**

| 시점 | 이체 1 (A→B) | 이체 2 (B→A) |
|---|---|---|
| 1 | A 잠금 | B 잠금 |
| 2 | B를 기다림 (이체 2가 쥠) | A를 기다림 (이체 1이 쥠) |
| 3 | 서로가 서로를 기다리는 원 → PostgreSQL이 1초(`deadlock_timeout` 기본값) 뒤 한쪽을 `40P01`로 취소 | |

- 테스트에서 양방향 100건(A→B 50, B→A 50)을 동시에 보내자 **89건이 실패**했다. 82건은 데드락(40P01), 7건은 락 대기 초과(55P03, 3초)였고 34.5초가 걸렸다. 돈은 틀어지지 않는다(실패한 이체는 롤백). 하지만 정상 요청 대부분이 실패한다.
- 데드락도 락 대기 초과와 같은 `CannotAcquireLockException`으로 와서 레슨 5 ②-b의 409 처리기로 간다. 레슨 5에서 소스로만 짐작했던 것을 여기서 실행으로 확인했다.

**항상 같은 순서로 잠그면**
- 두 이체 모두 계좌번호가 작은 쪽(A)부터 잠근다. 이체 2는 A를 기다리는 동안 B를 쥐고 있지 않으니 원이 생기지 않는다. 이체 1이 끝나면 이체 2가 A, B 순서로 잠근다.
- 수정 후 100건 모두 성공, 두 계좌 잔액이 처음(각 10,000원)으로 돌아왔고, 이체 전표 100개, 원장 ↔ 잔액 대사가 맞았다. 약 1.5초(세 번 강제 재실행).
- **순서 기준을 계좌번호로 한 이유:** 규칙 문서(`lock-order`)는 계좌 ID 오름차순을 예로 들지만, 핵심은 "모든 거래가 같은 기준"이다. 서비스는 계좌번호로 요청을 받고, 잠그기 전에는 ID를 모른다. 계좌번호는 유일하고 형식이 고정(`100-` + 10자리)이라 문자열 비교로 순서가 하나로 정해진다.
- **같은 계좌 이체:** 400 `SAME_ACCOUNT_TRANSFER`로 먼저 거부한다. 거부하지 않으면 같은 행을 두 번 잠그고(같은 트랜잭션이라 기다리지는 않는다), 엔티티의 이체 전표 불변식(①)에서 서버 오류가 난다.
- **실패하면:** 보내는 쪽 잔액 부족(`INSUFFICIENT_BALANCE`), 받는 쪽 한도 초과(`BALANCE_LIMIT_EXCEEDED`), 없는 계좌(`ACCOUNT_NOT_FOUND`)는 모두 `BusinessException`이라 트랜잭션이 롤백돼 두 계좌와 원장이 그대로다. 받는 쪽 한도 초과는 보내는 쪽 잔액을 이미 줄인 뒤에 실패하는 경로라, 커밋 경로 테스트로 보내는 쪽까지 되돌아가는 것을 확인했다.
- **함정:** 여러 계좌를 잠그는 기능이 늘어도 모두 같은 기준(계좌번호 순서)을 써야 한다. id는 계좌번호와 순서가 다를 수 있어서, 어떤 기능이 id 순서로 잠그면 이체와 섞여 다시 데드락이 난다.
- **결과:** 보내는 계좌의 결과(잔액)를 돌려준다. 받는 계좌의 잔액은 보내는 사람에게 보여 줄 정보가 아니다.


### 2-3. `AccountController` — 이체 API (③)

```java
@PostMapping("/{accountNumber}/transfers")
ApiResponse<AccountResponse> transfer(
        @PathVariable String accountNumber, @Valid @RequestBody TransferRequest request) {
    return ApiResponse.success(
            AccountResponse.from(accountApi.transfer(accountNumber, request.toAccountNumber(), request.amount())));
}

record TransferRequest(@NotBlank String toAccountNumber, @NotNull @Positive BigDecimal amount) {}
```

| 요청 (보내는 계좌 잔액 1,000원) | HTTP | `code` | 잔액 |
|---|---|---|---|
| 받는 계좌로 300원 | 200 | `SUCCESS`, `data`는 보내는 계좌(잔액 700) | 700 / 300 |
| 1,001원 | 422 | `INSUFFICIENT_BALANCE` | 1,000 / 0 |
| 받는 계좌 = 보내는 계좌 | 400 | `SAME_ACCOUNT_TRANSFER` | 1,000 |
| 없는 받는 계좌 | 404 | `ACCOUNT_NOT_FOUND`(응답에 계좌번호 없음) | 1,000 |
| 받는 계좌 없음·공백, 금액 없음·0 | 400 | `INVALID_REQUEST` | 1,000 |
| 금액 소수·최댓값 초과 | 400 | `INVALID_AMOUNT` | 1,000 |
| 없는 보내는 계좌 | 404 | `ACCOUNT_NOT_FOUND` | 받는 계좌 그대로 |

- **응답은 보내는 계좌만:** 받는 사람의 이름과 잔액은 보내는 사람이 볼 정보가 아니다. 테스트에서 응답에 받는 사람 이름과 계좌번호가 없는지 확인한다.
- **없는 계좌의 `code`:** 보내는 계좌가 없을 때와 받는 계좌가 없을 때 모두 `ACCOUNT_NOT_FOUND`다. 은행 앱은 이체 전에 "받는 분 확인"(수취인 조회)으로 받는 계좌를 먼저 확인하는데, 그 조회와 계좌 열거 대책은 인증(22)·마스킹(23) 레슨에서 함께 다룬다. 지금은 잔액 0원인 계좌에서 1원 이체를 보내 보면(받는 계좌가 있으면 422, 없으면 404) 돈을 움직이지 않고도 계좌가 있는지 알 수 있다. 레슨 4에서 정한 대로 응답을 숨기지 않고 인증·호출 횟수 제한으로 막는다(ROADMAP에 기록).
- **아직 위험한 것:** 출금과 같다. 인증이 없어 계좌번호만 알면 누구나 남의 계좌에서 이체할 수 있고(레슨 22), 멱등키가 없어 다시 보내면 두 번 이체된다(레슨 9).

---

## 3. 재현 → 수정 기록

| 재현 (실패) | 수정 | 결과 |
|---|---|---|
| enum에 `TRANSFER`를 넣고 이체 전표를 저장하자 `ck_journal_entries_entry_type` 위반. enum ↔ DB 테스트도 실패(2개) | V7에서 CHECK를 `TRANSFER` 포함으로 다시 만듦 | 통과 |
| 요청 방향대로 잠그는 이체: 양방향 100건 동시 → 89건 실패(데드락 40P01 82건, 락 대기 초과 55P03 7건), 34.5초 | 계좌번호 순서로 잠금 | 100건 모두 성공, 두 계좌 잔액 그대로, 이체 전표 100개, 대사 일치, 약 1.5초(세 번 강제 재실행) |
| 이체 API가 없어 모든 이체 요청이 404 `NOT_FOUND`(5개 실패) | 컨트롤러에 이체 엔드포인트, 정문에 `transfer` | 통과 |

---

## 4. 면접 예상 질문

**Q1. 계좌 이체는 원장에 어떻게 기록하나요?**
전표 하나에 두 줄로 적습니다. 차변 고객예금(보내는 계좌), 대변 고객예금(받는 계좌)입니다. 고객예금은 은행이 돌려줄 부채라, 보내는 쪽은 부채가 줄어 차변, 받는 쪽은 늘어 대변입니다. 돈이 은행 밖으로 나가지 않으니 현금 줄은 없습니다. 출금 전표와 입금 전표 두 개로 나누면 현금 계정에 실제로 없던 움직임이 남고, 한쪽만 남는 실수를 막기 어렵습니다.

**Q2. 전표 종류가 늘 때마다 CHECK 제약을 다시 만드는데, 더 나은 방법은?**
지금은 V3 → V6 → V7에서 `ck_journal_entries_entry_type`을 지우고 다시 만들었습니다. 계정과목을 V5에서 `ledger_accounts` 테이블 + 외래 키로 옮긴 것처럼, `entry_types` 참조 테이블을 두고 외래 키로 막으면 새 종류는 행 하나를 넣으면 됩니다. 종류마다 설명이나 "취소 가능 여부" 같은 속성도 함께 둘 수 있습니다. 종류가 세 개뿐이라 지금은 CHECK로 두고, 코드 enum과 DB가 어긋나면 테스트("코드의 전표 종류는 모두 DB가 허용한다")가 잡게 했습니다.

**Q3. 이체에서 데드락은 왜 생기고 어떻게 막나요?**
이체는 두 계좌를 잠급니다. A→B 이체가 A를 잠그고 B를 기다리는 동안, B→A 이체가 B를 잠그고 A를 기다리면 서로를 영원히 기다립니다. PostgreSQL은 이를 감지해 한쪽을 취소합니다(40P01). 요청 방향과 상관없이 모든 거래가 같은 기준(이 프로젝트는 계좌번호 순서)으로 잠그면 기다리는 원이 생기지 않습니다. 이 프로젝트에서 요청 방향대로 잠그자 양방향 100건 중 82건이 데드락으로 실패했고, 순서를 고정하자 모두 성공했습니다.

**Q4. 데드락이 나면 돈이 틀어지나요?**
아닙니다. 취소된 트랜잭션은 롤백돼 잔액과 원장이 그대로입니다. 문제는 정상 요청이 실패한다는 점입니다. 이 프로젝트에서는 409 "잠시 후 다시 시도"로 응답하고, SQLState(40P01)를 로그에 남겨 락 대기 초과(55P03)와 구분합니다. 락 순서를 고친 뒤에도 데드락이 보이면 어딘가 순서를 지키지 않는 코드가 있다는 신호입니다.

**Q5. 이체 API 응답에 무엇을 담나요?**
보내는 계좌의 결과(줄어든 잔액)만 담습니다. 받는 사람의 이름이나 잔액은 보내는 사람에게 보여 줄 정보가 아닙니다. 실패하면 `code`로 이유를 나눕니다. 잔액 부족은 422 `INSUFFICIENT_BALANCE`, 같은 계좌는 400 `SAME_ACCOUNT_TRANSFER`, 없는 계좌는 404 `ACCOUNT_NOT_FOUND`, 락 대기 초과나 데드락은 409 `CONCURRENT_TRANSACTION`입니다.
