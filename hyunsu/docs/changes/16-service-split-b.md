# 레슨 16 · 서비스 분리 B 모놀리스 안에서 소유권 먼저 나누기 (계정계는 보류, 송금은 송금 건)

- 범위: 물리 분리(C) 전에 앱 하나 안에서 데이터와 책임을 서비스 경계대로 나눈다. 계정계는 보류(`payment_holds`)만 알고, 송금 모듈이 송금 건(`interbank_transfers`)과 그 멱등 처리를 갖는다. 두 테이블은 서로를 외래 키로 가리키지 않고 "보류 번호 = 송금 번호"로만 잇는다
- 상태: 푸시
- 사용자 결정(16): 송금 건은 interbank-service, 계정계는 보류만(보류 설정·확정·해제를 멱등하게)
- 직접 정한 것
  - 보류가 업무 오류로 거절되면 선점한 송금 건을 지운다. 업무 오류는 저장하지 않고 같은 키로 다시 처리한다는 레슨 9 결정을 지킨다
  - 송금 API 응답에서 잔액을 뺐다. 송금 쪽은 잔액을 모른다(나뉜 뒤에는 다른 서비스). 잔액은 계좌 API로 본다
  - 보류 전(REQUESTED) 송금에 같은 키가 다시 오면 409 `INTERBANK_TRANSFER_IN_PROGRESS`

---

## 흐름

```
InterbankTransferFlow.transfer (트랜잭션 없음)
  1. 송금: claim         INSERT … ON CONFLICT (idempotency_key) DO NOTHING → REQUESTED   [커밋]
     이미 있으면: REQUESTED → 409 처리 중 / 그 밖 → 지금 상태
  2. 계정계: placeHold(보류 번호 = 송금 번호)  계좌 잠금 → 지급 가능 잔액·한도 → HELD      [커밋]
     업무 오류 → 송금 건 삭제 후 그 오류를 그대로(같은 키로 다시 처리 가능)
  3. 송금: markPending(보류 금액)                                                         [커밋]
     PENDING 이 아니면(복구가 먼저 실패로 닫음) 보내지 않고 releaseHold
  4. 대외계: send (트랜잭션 밖)
  5. 계정계 settleHold / releaseHold  →  송금: complete                                  [각각 커밋]

복구 resolve
  REQUESTED: 계정계 findHold — 없으면 FAILED, HELD 면 PENDING 으로 이어받아 조회
  그 밖: 상대 은행 조회(14와 같은 규칙) → 계정계 확정·해제 → 송금 건 닫기
```

계정계 반영을 송금 건보다 먼저 한다. 그 사이에 멈추면 송금 건이 열린 채 남고, 복구가 같은 보류 번호로 다시 반영한다(멱등).

## 운영 코드

### V25

- `payment_holds`: 보류 번호 UNIQUE, 상태별 필수값 CHECK, 앱 권한 SELECT·INSERT·상태 칸 UPDATE. 기존 송금 건에서 상태를 옮겨 채운다(SUCCEEDED→SETTLED, FAILED→RELEASED, 그 밖→HELD)
- `interbank_transfers`: 계좌 id·전표 id 칸 삭제(외래 키 함께), 보내는 계좌번호·멱등키·요청 해시 추가(계정계 멱등 기록에서 옮겨 채움, 해시 형식 CHECK), 상태 REQUESTED, 금액은 보류 뒤에 채움(REQUESTED·FAILED는 비어도 됨), DELETE 권한(거절된 선점 삭제)
- `idempotency_records`: 타행 송금 칸·범위를 지우고 결과 상태 CHECK를 V15 것으로 되돌림
- 임시 PostgreSQL에서 V1~V24 적용 → 송금 건 3건(UNKNOWN·SUCCEEDED·FAILED)과 멱등 기록 → V25 실행으로 확인했다. 보류 셋이 상태대로 생기고, 송금 건에 키·해시가 옮겨지고, 계좌 보류 금액 = HELD 보류 합계. 멱등 기록이 빠진 송금 건이 있으면 NOT NULL에서 멈춘다(조용히 넘어가지 않는다)

```sql
-- 서비스 분리 준비: 계정계는 보류(payment_holds)만, 송금 건(interbank_transfers)은 송금 쪽이 갖는다
-- 두 테이블은 서로를 외래 키로 가리키지 않는다(나중에 다른 DB 로 간다). 보류 번호 = 송금 건 번호로 잇는다

-- 계정계: 보류 한 건. 호출한 쪽이 보류 번호를 정해 넘긴다(같은 번호로 다시 오면 처음 보류를 돌려준다)
-- HELD(묶임) → SETTLED(확정: 잔액 차감 + 전표) / RELEASED(해제)
CREATE TABLE payment_holds (
    id               BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    hold_id          UUID           NOT NULL,
    account_id       BIGINT         NOT NULL,
    amount           NUMERIC(19, 0) NOT NULL,
    status           VARCHAR(20)    NOT NULL,
    held_at          TIMESTAMPTZ    NOT NULL,
    completed_at     TIMESTAMPTZ,
    journal_entry_id BIGINT,
    CONSTRAINT uq_payment_holds_hold_id UNIQUE (hold_id),
    CONSTRAINT fk_payment_holds_account FOREIGN KEY (account_id) REFERENCES accounts (id),
    CONSTRAINT fk_payment_holds_journal_entry FOREIGN KEY (journal_entry_id) REFERENCES journal_entries (id),
    CONSTRAINT ck_payment_holds_amount_positive CHECK (amount > 0),
    CONSTRAINT ck_payment_holds_status CHECK (status IN ('HELD', 'SETTLED', 'RELEASED')),
    CONSTRAINT ck_payment_holds_entry CHECK ((status = 'SETTLED') = (journal_entry_id IS NOT NULL)),
    CONSTRAINT ck_payment_holds_completed CHECK ((status = 'HELD') = (completed_at IS NULL))
);

-- 한도 집계(계좌의 그날 보류 합계)
CREATE INDEX ix_payment_holds_account ON payment_holds (account_id, held_at);

INSERT INTO payment_holds (hold_id, account_id, amount, status, held_at, completed_at, journal_entry_id)
SELECT public_id, account_id, amount,
       CASE status WHEN 'SUCCEEDED' THEN 'SETTLED' WHEN 'FAILED' THEN 'RELEASED' ELSE 'HELD' END,
       requested_at, completed_at, journal_entry_id
  FROM interbank_transfers;

GRANT SELECT, INSERT ON payment_holds TO pocketbank_app;
GRANT UPDATE (status, completed_at, journal_entry_id) ON payment_holds TO pocketbank_app;

-- 송금 건의 멱등 처리는 송금 쪽이 한다. 계정계 멱등 기록에서 옮긴다
ALTER TABLE interbank_transfers
    ADD COLUMN from_account_number VARCHAR(20),
    ADD COLUMN idempotency_key     VARCHAR(255),
    ADD COLUMN request_hash        VARCHAR(64);

UPDATE interbank_transfers t
   SET from_account_number = a.account_number
  FROM accounts a
 WHERE a.id = t.account_id;

UPDATE interbank_transfers t
   SET idempotency_key = r.idempotency_key, request_hash = r.request_hash
  FROM idempotency_records r
 WHERE r.interbank_transfer_id = t.public_id;

DELETE FROM idempotency_records WHERE scope = 'INTERBANK_TRANSFER';

-- 컬럼을 지우면 그 컬럼을 쓰는 CHECK·FK 도 함께 지워진다. 결과 상태 CHECK 는 V15 것으로 다시 만든다
ALTER TABLE idempotency_records
    DROP COLUMN interbank_transfer_id,
    DROP CONSTRAINT ck_idempotency_records_scope,
    ADD CONSTRAINT ck_idempotency_records_scope CHECK (scope IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER', 'CANCEL')),
    ADD CONSTRAINT ck_idempotency_records_result_state CHECK (
        (transaction_id IS NULL AND original_transaction_id IS NULL AND posted_at IS NULL
            AND account_number IS NULL AND owner_name IS NULL AND balance_after IS NULL
            AND account_status IS NULL AND account_opened_at IS NULL)
        OR
        (transaction_id IS NOT NULL AND posted_at IS NOT NULL
            AND account_number IS NOT NULL AND owner_name IS NOT NULL AND balance_after IS NOT NULL
            AND account_status IS NOT NULL AND account_opened_at IS NOT NULL
            AND (scope = 'CANCEL') = (original_transaction_id IS NOT NULL))
    );

-- 송금 건: 계정계 테이블(계좌·전표)을 가리키던 칸을 지운다
-- REQUESTED: 멱등키를 선점했고 보류는 아직이다. 금액은 보류가 정한 원 단위 금액을 받은 뒤에 채운다
-- 보류 전에 멈춰 실패로 닫힌 송금(FAILED)도 금액이 없을 수 있다
ALTER TABLE interbank_transfers
    DROP CONSTRAINT ck_interbank_transfers_entry,
    DROP COLUMN journal_entry_id,
    DROP COLUMN account_id,
    ALTER COLUMN from_account_number SET NOT NULL,
    ALTER COLUMN idempotency_key SET NOT NULL,
    ALTER COLUMN request_hash SET NOT NULL,
    ALTER COLUMN amount DROP NOT NULL,
    ADD CONSTRAINT uq_interbank_transfers_idempotency_key UNIQUE (idempotency_key),
    ADD CONSTRAINT ck_interbank_transfers_request_hash CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    ADD CONSTRAINT ck_interbank_transfers_amount_after_hold CHECK (status IN ('REQUESTED', 'FAILED') OR amount IS NOT NULL),
    DROP CONSTRAINT ck_interbank_transfers_status,
    ADD CONSTRAINT ck_interbank_transfers_status
        CHECK (status IN ('REQUESTED', 'PENDING', 'SUCCEEDED', 'FAILED', 'UNKNOWN', 'MANUAL_REVIEW'));

DROP INDEX ix_interbank_transfers_open;
CREATE INDEX ix_interbank_transfers_open ON interbank_transfers (requested_at)
    WHERE status IN ('REQUESTED', 'PENDING', 'UNKNOWN', 'MANUAL_REVIEW');

-- 보류가 거절되면 선점한 송금 건을 지워 같은 키로 다시 처리할 수 있게 한다(업무 오류는 저장하지 않는다)
GRANT UPDATE (amount) ON interbank_transfers TO pocketbank_app;
GRANT DELETE ON interbank_transfers TO pocketbank_app;
```

### 계정계: `HoldService`

- 같은 보류 번호로 다시 오면 처음 보류를 돌려준다. 계좌를 먼저 잠근 뒤 찾아, 같은 번호가 동시에 와도 한 번만 묶는다. 계좌·금액이 다르면 `IDEMPOTENCY_KEY_REUSED`
- 확정·해제도 멱등. 확정된 보류를 해제하거나 그 반대는 `IllegalStateException`(일어나면 버그)
- 한도는 해제되지 않은 보류를, 보류 대사는 HELD 보류 합계를 센다

```java
    // 지급 가능 잔액을 확인하고 묶는다. 타행 송금은 일일 이체 한도에 들어간다
    // 계좌를 먼저 잠근 뒤 같은 번호의 보류를 찾는다. 같은 번호가 동시에 와도 계좌 잠금에서 줄을 서 한 번만 묶는다
    @Transactional
    public HoldResult place(UUID holdId, String accountNumber, BigDecimal amount) {
        AccountEntity account = accountRepository
                .findForUpdateByAccountNumber(accountNumber)
                .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));
        Optional<PaymentHoldEntity> existing = paymentHoldRepository.findByHoldId(holdId);
        if (existing.isPresent()) {
            // 같은 번호로 다른 계좌·금액이 오면 다른 요청이다. 앞 보류를 돌려주면 부르는 쪽이 다른 돈이 묶인 줄 안다
            if (!existing.get().getAccountId().equals(account.getId())
                    || existing.get().getAmount().compareTo(amount) != 0) {
                throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
            }
            return toResult(existing.get());
        }
        BigDecimal won = account.hold(amount);
        Instant now = Instant.now(clock);
        dailyTransferLimit.check(account.getId(), won, now);
        PaymentHoldEntity hold = paymentHoldRepository.save(PaymentHoldEntity.hold(holdId, account.getId(), won, now));
        return toResult(hold);
    }

    // 묶은 돈이 실제로 나간다: 잔액·보류 차감 + 전표(고객예금 차변 / 타행환 미결제 대변)
    // 잠금 순서: 보류 → 계좌 → 영업일
    @Transactional
    public HoldResult settle(UUID holdId) {
        PaymentHoldEntity hold = lockHold(holdId);
        AccountEntity account = lockAccount(hold.getAccountId());
        switch (hold.getStatus()) {
            case SETTLED -> {}
            case RELEASED -> throw new IllegalStateException("released hold cannot be settled: " + holdId);
            case HELD -> {
                Instant now = Instant.now(clock);
                account.settleHold(hold.getAmount());
                LocalDate accountingDate = businessCalendar.lockCurrentBusinessDate();
                JournalEntryEntity entry = journalEntryRepository.save(
                        JournalEntryEntity.interbankTransfer(account.getId(), hold.getAmount(), now, accountingDate));
                hold.settle(entry.getId(), now);
            }
        }
        return toResult(hold);
    }

    @Transactional
    public HoldResult release(UUID holdId) {
        PaymentHoldEntity hold = lockHold(holdId);
        AccountEntity account = lockAccount(hold.getAccountId());
        switch (hold.getStatus()) {
            case RELEASED -> {}
            case SETTLED -> throw new IllegalStateException("settled hold cannot be released: " + holdId);
            case HELD -> {
                account.releaseHold(hold.getAmount());
                hold.release(Instant.now(clock));
            }
        }
        return toResult(hold);
    }
```

`HoldResult(holdId, status, amount)`, `HoldStatus`, `AccountApi.placeHold·settleHold·releaseHold·findHold`. 계정계에서 `InterbankTransferService`·송금 엔티티·송금 공개 타입·멱등 저장소의 타행 송금 메서드를 지웠다.

### 송금 모듈: 송금 건과 흐름

```java
    // 처음 보는 키면 송금 건(REQUESTED)을 만들고, 이미 있으면 그 송금 건을 돌려준다. 같은 키에 다른 내용이면 거부한다
    // 같은 키가 동시에 오면 INSERT 가 앞의 선점 트랜잭션이 끝날 때까지만 기다린다(보류·송금까지 기다리지 않는다)
    // 앞 요청의 보류가 거절돼 송금 건이 지워졌으면 한 번 더 선점한다
    @Transactional
    Claim claim(
            IdempotencyKey key,
            String fromAccountNumber,
            String toBankCode,
            String toAccountNumber,
            BigDecimal amount) {
        String requestHash = hash(new Request(fromAccountNumber, toBankCode, toAccountNumber, normalize(amount)));
        for (int attempt = 0; attempt < 2; attempt++) {
            UUID publicId = UUID.randomUUID();
            Instant requestedAt = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
            int inserted = jdbcClient
                    .sql("INSERT INTO interbank_transfers (public_id, idempotency_key, request_hash,"
                            + " from_account_number, to_bank_code, to_account_number, status, requested_at)"
                            + " VALUES (:publicId, :key, :hash, :from, :bank, :to, 'REQUESTED', :requestedAt)"
                            + " ON CONFLICT (idempotency_key) DO NOTHING")
                    .param("publicId", publicId)
                    .param("key", key.value())
                    .param("hash", requestHash)
                    .param("from", fromAccountNumber)
                    .param("bank", toBankCode)
                    .param("to", toAccountNumber)
                    .param("requestedAt", Timestamp.from(requestedAt))
                    .update();
            if (inserted == 1) {
                return new Claim(
                        new InterbankTransferResult(publicId, InterbankTransferStatus.REQUESTED, null, requestedAt),
                        true);
            }
            Optional<InterbankTransferEntity> existing = repository.findByIdempotencyKey(key.value());
            if (existing.isPresent()) {
                if (!existing.get().getRequestHash().equals(requestHash)) {
                    throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
                }
                return new Claim(existing.get().toResult(), false);
            }
        }
        throw new IllegalStateException("idempotency key kept disappearing: " + key.value());
    }
```

```java
    // 보류가 거절되면(잔액 부족·한도·정지 등) 그 업무 오류를 그대로 던진다
    public InterbankTransferResult transfer(
            IdempotencyKey key,
            String fromAccountNumber,
            String toBankCode,
            String toAccountNumber,
            BigDecimal amount) {
        Claim claim = store.claim(key, fromAccountNumber, toBankCode, toAccountNumber, amount);
        if (!claim.created()) {
            // 보류 전이면 앞 요청이 아직 처리 중이다. 그 보류가 거절되면 이 송금 번호는 지워진다
            if (claim.transfer().status() == InterbankTransferStatus.REQUESTED) {
                throw new BusinessException(ErrorCode.INTERBANK_TRANSFER_IN_PROGRESS);
            }
            return claim.transfer();
        }
        UUID id = claim.transfer().transactionId();
        HoldResult hold;
        try {
            hold = accountApi.placeHold(id, fromAccountNumber, amount);
        } catch (BusinessException rejected) {
            store.deleteRequested(id);
            throw rejected;
        }
        InterbankTransferResult pending = store.markPending(id, hold.amount());
        // 함정: 보류가 늦어 복구 작업이 "보류 없음"으로 먼저 실패로 닫았을 수 있다. 그대로 보내면 돈이 나가고 고객은 실패로 받는다
        if (pending.status() != InterbankTransferStatus.PENDING) {
            accountApi.releaseHold(id);
            return pending;
        }
        return switch (externalBankApi.send(
                new OutboundTransfer(id, toBankCode, toAccountNumber, hold.amount(), pending.requestedAt()))) {
            case COMPLETED -> succeed(id);
            case REJECTED, NOT_DELIVERED -> fail(id);
            case UNKNOWN -> {
                errorReporter.reportInterbankOutcomeUnknown();
                yield store.complete(id, Outcome.UNKNOWN);
            }
        };
    }
```

```java
    // 끝나지 않은 송금을 닫는다. 다시 보내지 않는다
    // 함정: 시간이 지났다는 이유만으로 실패로 닫지 않는다. "요청 없음"도 처리 마감이 지난 뒤에만 실패다(조회가 원요청보다 먼저 닿았을 수 있다)
    void resolve(OpenInterbankTransfer transfer) {
        UUID id = transfer.transactionId();
        InterbankTransferStatus status = transfer.status();
        if (status == InterbankTransferStatus.REQUESTED) {
            // 보류 단계에서 멈췄다. 보류가 없으면 돈도 안 묶였고 보내지도 않았다
            Optional<HoldResult> hold = accountApi.findHold(id);
            if (hold.isEmpty()) {
                store.complete(id, Outcome.FAILED);
                return;
            }
            store.markPending(id, hold.get().amount());
            status = InterbankTransferStatus.PENDING;
        }
        Instant now = Instant.now(clock);
        switch (externalBankApi.inquire(id)) {
            case COMPLETED -> {
                succeed(id);
                return;
            }
            case REJECTED -> {
                fail(id);
                return;
            }
            case NOT_FOUND -> {
                if (now.isAfter(transfer.requestedAt().plus(recoveryProperties.notFoundFinalAfter()))) {
                    fail(id);
                    return;
                }
            }
            case UNKNOWN -> {}
        }
        if (now.isAfter(transfer.requestedAt().plus(recoveryProperties.manualReviewAfter()))) {
            if (store.markManualReview(id)) {
                log.error("interbank transfer needs manual review requestId={}", id);
                errorReporter.reportInterbankManualReview();
            }
            return;
        }
        // 이미 UNKNOWN 이면 바꿀 게 없다. 매 분 잠금 트랜잭션을 돌지 않는다
        if (status == InterbankTransferStatus.PENDING) {
            store.complete(id, Outcome.UNKNOWN);
        }
    }

    private InterbankTransferResult succeed(UUID id) {
        accountApi.settleHold(id);
        return store.complete(id, Outcome.SUCCEEDED);
    }

    private InterbankTransferResult fail(UUID id) {
        accountApi.releaseHold(id);
        return store.complete(id, Outcome.FAILED);
    }
}
```

그 밖: `InterbankTransferEntity`·`InterbankTransferRepository`·`InterbankTransferStatus`(REQUESTED 추가)·`InterbankTransferResult`(잔액 없음)·`OpenInterbankTransfer`(모듈 안)를 송금 모듈로, 복구 작업은 송금 저장소에서 미완료 송금을 읽는다. 채널계는 송금 상태를 송금 모듈에서 읽고 응답에서 잔액을 뺐다. `ErrorCode.INTERBANK_TRANSFER_IN_PROGRESS`(409)

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `HoldServiceTest` (새, `InterbankTransferServiceTest` 대체) | 묶기는 지급 가능 잔액만, 묶은 돈은 출금·이체·입금 취소 불가, 확정 전표·대사, 해제, 같은 번호 한 번만·다른 금액 거부, 확정·해제 멱등과 반대 전이 거부, 한도 3개, 정지 계좌, 타행 송금 전표 취소 불가, 없는 보류 |
| `InterbankTransferFlowTest` | 새 흐름 기준으로 다시 씀: 트랜잭션 밖 호출, 보류 거절 → 같은 키로 다시 처리, 결과 모름, 연결 실패, 같은 키 재요청, 같은 키 다른 내용, 같은 키 보류 전 409, 조회 복구 6개, 보류 전 멈춤(보류 없음 → 실패 / 보류 있음 → 이어받기), 확정 뒤 멈춤, 늦은 보류(복구가 먼저 닫음 → 보내지 않고 해제) |
| `AccountConcurrencyTest` | 보류와 출금 동시 → 1건만, 같은 보류에 확정·해제 동시 → 한쪽만 |
| `LedgerReconciliationTest` | 보류 대사를 보류 기준으로 |
| `InterbankTransferRecoveryJobTest` | 송금 저장소에서 읽음 |
| `InterbankTransferControllerTest` | 응답 잔액 단언을 DB로 |
| `AccountResponseMappingTest` | API 상태 값 `REQUESTED` |
| `AccountDomainTestConfig`, `TestAccounts` | `HoldService` 빈, 보류·송금 건 정리 |

## 검증

- `./gradlew check` 종료 코드 0, 테스트 549개 통과
- 재현 → 수정: 늦은 보류(리뷰 MUST FIX) — 보류 직전에 복구가 송금 건을 실패로 닫게 해 보니 상대 은행에 보냄(실패) → 보내지 않고 해제(통과)
- 돌연변이(모두 잡힘, 되돌림): 거절된 송금 건을 안 지움, 같은 보류 번호 재사용 확인 없음, 확정된 보류를 다시 확정, 보류 없는 REQUESTED 처리 없음, 보류 대사가 확정된 보류도 셈
- V25 데이터 이전: 위 임시 PostgreSQL 확인
- 서브 에이전트 리뷰
  - MUST FIX 1: 늦은 보류 → (a) 반영. (b) "이 보류 번호는 무효" 기록(TCC 빈 롤백·매달림 방지)은 HTTP로 나뉘면 꼭 필요해 C로
  - SHOULD IMPROVE: 같은 보류 번호 다른 내용 거부, 보류 전 재요청 409와 주석, 안 쓰는 잔액 필드·getter 삭제, 해시 형식 CHECK → 반영. 송금 건 ↔ 보류 교차 대사 → C(나뉘면 SQL 조인이 안 돼 API·배치로 만든다)
  - ALTERNATIVE: 삭제 대신 REJECTED + 부분 유니크(DELETE 권한이 끝난 행까지 지울 수 있다), 보류 용도 칸. 지금은 유지
  - DEFER(C): HTTP 타임아웃·5xx는 결과 모름(4xx 업무 오류일 때만 삭제), 확정·해제 반대 전이를 409로, `findHold`의 없음과 오류 구분, 교차 대사
  - DEFER(C, 다른 세션 리뷰): 보류에서 계좌 락 대기를 넘기면(`PessimisticLockingFailureException`) 송금 건이 REQUESTED로 남는다. 고객은 409 "다시 시도"를 받지만 같은 키로 다시 보내면 409 "처리 중", 복구 뒤에는 FAILED만 받는다. 돈은 묶이지 않는다(보류 트랜잭션은 롤백). C에서 계정계가 락 충돌을 "반영 안 됨" 4xx로 답하게 하고 그 응답도 송금 건 삭제 대상에 넣는다
- 작업 중 다른 Claude 세션이 같은 폴더에서 `gradlew check`를 돌려 결과 파일이 충돌했다. 그 빌드가 끝난 뒤 다시 돌렸다

## 남은 작업

- C: Gradle 서비스 3개 + `common-web`, 서비스 간 HTTP, 보류 무효 기록, 교차 대사, compose, 장애 전파 테스트 켜기
