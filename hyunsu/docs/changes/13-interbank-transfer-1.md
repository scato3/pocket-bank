# 레슨 12a·13 · 타행 송금 ① 보류 → 상대 은행 호출 → 확정·해제·결과 모름

- 범위: 지급 보류(12a)와 HTTP 타행 송금(13)을 기능 하나로 만든다. 결과 모름 송금을 조회로 닫기(14)·반환 보상(15)·로컬 가짜 은행 앱은 다음 기능
- 상태: 푸시
- 사용자 결정
  - 상대 은행은 요청 안에서 동기로 부른다(트랜잭션 밖, 짧은 타임아웃). 타임아웃은 결과 모름으로 보류를 유지한다
  - 테스트는 WireMock, 로컬 실행은 작은 가짜 은행 앱(다음 기능)
  - 확정 분개: 고객예금 차변 / 타행환 미결제(`INTERBANK_PAYABLE`, 부채) 대변. 보류할 때는 분개하지 않는다
  - 일일 이체 한도에 포함(보류할 때부터 센다), 수수료 없음
- 직접 정한 것: 보류는 계좌 행의 합계(`held_amount`)와 송금 건 상태로 둔다(보류 전용 테이블은 다른 보류 사유가 생길 때). 흐름은 채널계가 맡는다(대외계는 통신만, 계정계는 대외계를 모른다는 기존 모듈 규칙)

---

## 흐름

```
POST /api/accounts/{no}/interbank-transfers  (Idempotency-Key)
  채널계 InterbankTransferFlow  (트랜잭션 없음)
    1. 계정계 requestInterbankTransfer   [트랜잭션 ①]
         멱등키 선점 → 계좌 잠금 → hold(지급 가능 잔액 확인) → 한도 → 송금 건 PENDING → 커밋
         같은 키로 다시 오면 created=false 와 지금 상태만 돌려준다(다시 보내지 않는다)
    2. 대외계 ExternalBankApi.send        [트랜잭션 없음, 커넥션도 안 쥔다]
         COMPLETED / REJECTED / NOT_DELIVERED(연결 실패) / UNKNOWN(타임아웃·5xx·끊김·모르는 값)
    3. 계정계 completeInterbankTransfer  [트랜잭션 ②]
         송금 건 잠금 → 끝났으면 그대로 → UNKNOWN 이면 상태만 → 계좌 잠금
         성공: 잔액·보류 차감 + 전표(고객예금 차변 / 타행환 미결제 대변)
         실패: 보류만 해제
  응답: SUCCEEDED 200 / PENDING·UNKNOWN 202 / FAILED 422 INTERBANK_TRANSFER_REJECTED
GET  /api/accounts/{no}/interbank-transfers/{transactionId}  상태 조회
```

예: 잔액 1,000원 계좌가 700원을 보낸다.
- 보류 직후: 잔액 1,000 · 지급 가능 300. 이때 500원 출금은 `INSUFFICIENT_BALANCE`
- 상대 은행이 3초 안에 답하지 않으면 202 UNKNOWN. 보류 700은 그대로다. 상대가 실제로 입금했을 수 있어 실패로 보고 돈을 풀면 두 번 나간다
- 완료 응답이면 잔액 300 · 보류 0, 거래 내역에 `INTERBANK_TRANSFER_OUT`

## 운영 코드

### V23 마이그레이션

- `accounts.held_amount`와 CHECK `0 ≤ held_amount ≤ balance`: 보류가 잔액을 넘지 못한다. 앱 계정은 이 칸만 더 UPDATE 한다
- 계정과목 `INTERBANK_PAYABLE`: 확정된 송금은 상대 은행에 줄 돈이다. 현금은 기관 간 차액 결제 때 나간다
- `interbank_transfers`: 송금 한 건. `public_id`는 상대 은행에 보내는 요청 번호다. 상태별 필수값(성공이면 전표, 성공·실패면 완료 시각)을 CHECK로 지킨다
- 멱등 기록: 기존 `transaction_id`는 전표 번호 FK라 송금 건을 담지 못한다. `interbank_transfer_id`(송금 건 FK)를 따로 두고 결과 상태 CHECK에 세 번째 가지(타행 송금 완료)를 더했다

```diff
diff --git a/hyunsu/src/main/resources/db/migration/V23__create_interbank_transfers.sql b/hyunsu/src/main/resources/db/migration/V23__create_interbank_transfers.sql
new file mode 100644
index 0000000..04900a4
--- /dev/null
+++ b/hyunsu/src/main/resources/db/migration/V23__create_interbank_transfers.sql
@@ -0,0 +1,74 @@
+-- 타행 송금: 보류 금액, 송금 건, 타행환 미결제 계정
+
+-- 결과를 기다리는 송금이 묶어 둔 금액. 지급 가능 잔액 = balance - held_amount
+ALTER TABLE accounts
+    ADD COLUMN held_amount NUMERIC(19, 0) NOT NULL DEFAULT 0,
+    ADD CONSTRAINT ck_accounts_held_amount CHECK (held_amount >= 0 AND held_amount <= balance);
+
+GRANT UPDATE (held_amount) ON accounts TO pocketbank_app;
+
+-- 확정된 타행 송금은 상대 은행에 줄 돈이다. 기관 간 차액 결제 때 실제로 나간다
+INSERT INTO ledger_accounts (code, name, account_type, normal_side) VALUES
+    ('INTERBANK_PAYABLE', '타행환 미결제', 'LIABILITY', 'CREDIT');
+
+ALTER TABLE journal_entries DROP CONSTRAINT ck_journal_entries_entry_type;
+ALTER TABLE journal_entries
+    ADD CONSTRAINT ck_journal_entries_entry_type
+        CHECK (entry_type IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER', 'REVERSAL', 'INTERBANK_TRANSFER'));
+
+-- 송금 한 건. public_id 는 상대 은행에 보내는 요청 번호이기도 하다(같은 번호로 다시 보내면 상대가 한 번만 처리한다)
+-- PENDING(보류, 결과 기다림) → SUCCEEDED(보류 확정, 전표) / FAILED(보류 해제) / UNKNOWN(보류 유지) → SUCCEEDED / FAILED
+CREATE TABLE interbank_transfers (
+    id                  BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
+    public_id           UUID           NOT NULL,
+    account_id          BIGINT         NOT NULL,
+    to_bank_code        VARCHAR(3)     NOT NULL,
+    to_account_number   VARCHAR(20)    NOT NULL,
+    amount              NUMERIC(19, 0) NOT NULL,
+    status              VARCHAR(20)    NOT NULL,
+    requested_at        TIMESTAMPTZ    NOT NULL,
+    completed_at        TIMESTAMPTZ,
+    journal_entry_id    BIGINT,
+    CONSTRAINT uq_interbank_transfers_public_id UNIQUE (public_id),
+    CONSTRAINT fk_interbank_transfers_account FOREIGN KEY (account_id) REFERENCES accounts (id),
+    CONSTRAINT fk_interbank_transfers_journal_entry FOREIGN KEY (journal_entry_id) REFERENCES journal_entries (id),
+    CONSTRAINT ck_interbank_transfers_amount_positive CHECK (amount > 0),
+    CONSTRAINT ck_interbank_transfers_status CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'UNKNOWN')),
+    CONSTRAINT ck_interbank_transfers_entry CHECK ((status = 'SUCCEEDED') = (journal_entry_id IS NOT NULL)),
+    CONSTRAINT ck_interbank_transfers_completed CHECK ((status IN ('SUCCEEDED', 'FAILED')) = (completed_at IS NOT NULL))
+);
+
+-- 한도 집계(계좌의 그날 송금 합계)
+CREATE INDEX ix_interbank_transfers_account ON interbank_transfers (account_id, requested_at);
+
+GRANT SELECT, INSERT ON interbank_transfers TO pocketbank_app;
+GRANT UPDATE (status, completed_at, journal_entry_id) ON interbank_transfers TO pocketbank_app;
+
+-- 타행 송금의 멱등 기록은 전표가 아니라 송금 건을 가리킨다(요청 때는 전표가 없다). 결과는 송금 건의 지금 상태를 읽는다
+ALTER TABLE idempotency_records
+    ADD COLUMN interbank_transfer_id UUID,
+    ADD CONSTRAINT fk_idempotency_records_interbank_transfer
+        FOREIGN KEY (interbank_transfer_id) REFERENCES interbank_transfers (public_id),
+    DROP CONSTRAINT ck_idempotency_records_scope,
+    ADD CONSTRAINT ck_idempotency_records_scope
+        CHECK (scope IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER', 'CANCEL', 'INTERBANK_TRANSFER')),
+    DROP CONSTRAINT ck_idempotency_records_result_state,
+    -- 선점(결과 없음) / 거래 완료(전표 결과 스냅샷) / 타행 송금 완료(송금 건 번호만)
+    ADD CONSTRAINT ck_idempotency_records_result_state CHECK (
+        (transaction_id IS NULL AND original_transaction_id IS NULL AND posted_at IS NULL
+            AND account_number IS NULL AND owner_name IS NULL AND balance_after IS NULL
+            AND account_status IS NULL AND account_opened_at IS NULL AND interbank_transfer_id IS NULL)
+        OR
+        (scope <> 'INTERBANK_TRANSFER' AND interbank_transfer_id IS NULL
+            AND transaction_id IS NOT NULL AND posted_at IS NOT NULL
+            AND account_number IS NOT NULL AND owner_name IS NOT NULL AND balance_after IS NOT NULL
+            AND account_status IS NOT NULL AND account_opened_at IS NOT NULL
+            AND (scope = 'CANCEL') = (original_transaction_id IS NOT NULL))
+        OR
+        (scope = 'INTERBANK_TRANSFER' AND interbank_transfer_id IS NOT NULL
+            AND transaction_id IS NULL AND original_transaction_id IS NULL AND posted_at IS NULL
+            AND account_number IS NULL AND owner_name IS NULL AND balance_after IS NULL
+            AND account_status IS NULL AND account_opened_at IS NULL)
+    );
+
+GRANT UPDATE (interbank_transfer_id) ON idempotency_records TO pocketbank_app;
```

### 계정계: 보류와 지급 가능 잔액

- 나가는 돈은 모두 `withdraw → requireAvailable`을 지나므로 출금·당행 이체·입금 취소가 한 번에 지급 가능 잔액으로 검사된다
- `settleHold`는 상태를 보지 않는다. 보류 중에 계좌가 정지돼도 상대 은행은 이미 입금했다
- 보류 중인 계좌는 해지되지 않는다(해지는 잔액 0이 조건이고 CHECK가 보류 ≤ 잔액)

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
index 134b0d1..4f05688 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
@@ -38,6 +38,10 @@ class AccountEntity {
     @Column(name = "balance", nullable = false, precision = 19, scale = 0)
     private BigDecimal balance;
 
+    // 결과를 기다리는 타행 송금이 묶어 둔 금액. 나가는 돈은 balance 가 아니라 지급 가능 잔액(balance - heldAmount)으로 본다
+    @Column(name = "held_amount", nullable = false, precision = 19, scale = 0)
+    private BigDecimal heldAmount;
+
     @Enumerated(EnumType.STRING)
     @Column(name = "status", nullable = false, length = 20)
     private AccountStatus status;
@@ -52,6 +56,7 @@ class AccountEntity {
         account.accountNumber = accountNumber;
         account.ownerName = normalizeOwnerName(ownerName);
         account.balance = BigDecimal.ZERO;
+        account.heldAmount = BigDecimal.ZERO;
         account.status = AccountStatus.ACTIVE;
         // TIMESTAMPTZ 는 마이크로초까지만 저장한다(그 아래는 반올림). 미리 자르지 않으면 저장 전 값과 다시 읽은 값이 다르다
         account.openedAt = openedAt.truncatedTo(ChronoUnit.MICROS);
@@ -119,11 +124,34 @@ class AccountEntity {
     // 잔액 확인과 차감은 같은 락 안에 있어야 한다. 호출하는 쪽이 계좌를 잠그고 읽는다
     BigDecimal withdraw(BigDecimal amount) {
         requireCanSend();
+        BigDecimal won = requireAvailable(amount);
+        this.balance = balance.subtract(won);
+        return won;
+    }
+
+    // 타행 송금 결과를 기다리는 동안 돈을 묶는다. 잔액과 원장은 결과가 확정될 때 바뀐다
+    BigDecimal hold(BigDecimal amount) {
+        requireCanSend();
+        BigDecimal won = requireAvailable(amount);
+        this.heldAmount = heldAmount.add(won);
+        return won;
+    }
+
+    // 송금 성공: 묶은 돈이 실제로 나간다. 보류 중에 계좌가 정지돼도 확정한다(상대 은행은 이미 입금했다)
+    void settleHold(BigDecimal amount) {
+        this.heldAmount = heldAmount.subtract(amount);
+        this.balance = balance.subtract(amount);
+    }
+
+    void releaseHold(BigDecimal amount) {
+        this.heldAmount = heldAmount.subtract(amount);
+    }
+
+    private BigDecimal requireAvailable(BigDecimal amount) {
         BigDecimal won = requireWholeWon(amount);
-        if (balance.compareTo(won) < 0) {
+        if (getAvailableBalance().compareTo(won) < 0) {
             throw new BusinessException(ErrorCode.INSUFFICIENT_BALANCE);
         }
-        this.balance = balance.subtract(won);
         return won;
     }
 
@@ -211,6 +239,10 @@ class AccountEntity {
         return balance;
     }
 
+    BigDecimal getAvailableBalance() {
+        return balance.subtract(heldAmount);
+    }
+
     AccountStatus getStatus() {
         return status;
     }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountRepository.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountRepository.java
index 3d3aae1..b340aa9 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountRepository.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountRepository.java
@@ -15,6 +15,10 @@ interface AccountRepository extends JpaRepository<AccountEntity, Long> {
     @Lock(LockModeType.PESSIMISTIC_WRITE)
     Optional<AccountEntity> findForUpdateByAccountNumber(String accountNumber);
 
+    // 타행 송금 결과를 반영할 때 송금 건의 계좌 id 로 잠근다
+    @Lock(LockModeType.PESSIMISTIC_WRITE)
+    Optional<AccountEntity> findForUpdateById(long id);
+
     // 계좌번호만 읽는다. 엔티티로 읽으면 위 잠금 조회가 그 오래된 엔티티를 돌려준다
     // 함정: @Query 없이 이름만 두면 find 와 By 사이(AccountNumber)는 무시되고 엔티티 전체를 읽는다
     @Query("SELECT a.accountNumber FROM AccountEntity a WHERE a.id = :id")
```

### 계정계: 송금 요청·결과 반영·조회

- 잠금 순서
  - 요청: 멱등키 → 계좌
  - 결과 반영: 송금 건 → 계좌 → 영업일
  - 계좌를 쥔 채 이미 있는 송금 건을 기다리는 곳이 없어 순환이 생기지 않는다
- 결과 반영은 송금 건을 잠근 뒤 "이미 끝났나"를 본다. 같은 송금에 성공과 실패가 동시에 와도 보류를 한 번만 확정·해제한다
- 타행 송금 전표는 취소 API로 되돌리지 않는다(상대 은행에 간 돈이다. 반환은 15번 보상)
- `InterbankTransferRequested.created`: 리뷰에서 MUST FIX로 나온 문제를 막는다(아래 검증)

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
index b4818b2..99d4d1d 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
@@ -2,6 +2,9 @@ package com.pocketbank.account.domain;
 
 import com.pocketbank.account.AccountResult;
 import com.pocketbank.account.IdempotencyKey;
+import com.pocketbank.account.InterbankTransferOutcome;
+import com.pocketbank.account.InterbankTransferRequested;
+import com.pocketbank.account.InterbankTransferResult;
 import com.pocketbank.account.TransactionResult;
 import com.pocketbank.account.domain.IdempotencyStore.Scope;
 import com.pocketbank.account.domain.JournalEntryEntity.EntryType;
@@ -29,6 +32,7 @@ public class AccountService {
 
     private final AccountRepository accountRepository;
     private final JournalEntryRepository journalEntryRepository;
+    private final InterbankTransferRepository interbankTransferRepository;
     private final DailyTransferLimit dailyTransferLimit;
     private final IdempotencyStore idempotencyStore;
     private final BusinessCalendar businessCalendar;
@@ -37,12 +41,14 @@ public class AccountService {
     public AccountService(
             AccountRepository accountRepository,
             JournalEntryRepository journalEntryRepository,
+            InterbankTransferRepository interbankTransferRepository,
             DailyTransferLimit dailyTransferLimit,
             IdempotencyStore idempotencyStore,
             BusinessCalendar businessCalendar,
             Clock clock) {
         this.accountRepository = accountRepository;
         this.journalEntryRepository = journalEntryRepository;
+        this.interbankTransferRepository = interbankTransferRepository;
         this.dailyTransferLimit = dailyTransferLimit;
         this.idempotencyStore = idempotencyStore;
         this.businessCalendar = businessCalendar;
@@ -112,6 +118,93 @@ public class AccountService {
 
     private record CancelRequest(String accountNumber, UUID transactionNumber) {}
 
+    private record InterbankTransferRequest(
+            String fromAccountNumber, String toBankCode, String toAccountNumber, String amount) {}
+
+    // 타행 송금 1단계: 돈을 보류하고 송금 건(PENDING)을 남긴다. 상대 은행 호출은 이 트랜잭션이 커밋된 뒤에 한다
+    // 같은 키로 다시 오면 새로 보류하지 않고 그 송금 건의 지금 상태를 돌려준다
+    @Transactional
+    public InterbankTransferRequested requestInterbankTransfer(
+            IdempotencyKey key,
+            String fromAccountNumber,
+            String toBankCode,
+            String toAccountNumber,
+            BigDecimal amount) {
+        Optional<UUID> replay = idempotencyStore.claimInterbankTransfer(
+                key.value(),
+                new InterbankTransferRequest(fromAccountNumber, toBankCode, toAccountNumber, normalize(amount)));
+        if (replay.isPresent()) {
+            InterbankTransferEntity transfer = interbankTransferRepository
+                    .findByPublicId(replay.get())
+                    .orElseThrow(() -> new IllegalStateException("idempotency record points to a missing transfer"));
+            return new InterbankTransferRequested(
+                    toInterbankResult(transfer, accountRepository.getReferenceById(transfer.getAccountId())), false);
+        }
+        AccountEntity account = lockAccount(fromAccountNumber);
+        BigDecimal won = account.hold(amount);
+        Instant requestedAt = Instant.now(clock);
+        dailyTransferLimit.check(account.getId(), won, requestedAt);
+        InterbankTransferEntity transfer = interbankTransferRepository.save(
+                InterbankTransferEntity.request(account.getId(), toBankCode, toAccountNumber, won, requestedAt));
+        idempotencyStore.completeInterbankTransfer(key.value(), transfer.getPublicId());
+        return new InterbankTransferRequested(toInterbankResult(transfer, account), true);
+    }
+
+    // 타행 송금 2단계: 상대 은행 결과를 반영한다. 성공이면 보류 확정 + 전표, 실패면 보류 해제, 모르면 보류 유지
+    // 이미 끝난(성공·실패) 송금은 그대로 둔다. 같은 결과가 두 번 와도 보류를 한 번만 확정·해제한다
+    // 잠금 순서: 송금 건 → 계좌 → 영업일
+    @Transactional
+    public InterbankTransferResult completeInterbankTransfer(UUID transactionId, InterbankTransferOutcome outcome) {
+        InterbankTransferEntity transfer = interbankTransferRepository
+                .findForUpdateByPublicId(transactionId)
+                .orElseThrow(() -> new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND));
+        if (transfer.isCompleted()) {
+            return toInterbankResult(transfer, accountRepository.getReferenceById(transfer.getAccountId()));
+        }
+        if (outcome == InterbankTransferOutcome.UNKNOWN) {
+            transfer.markUnknown();
+            return toInterbankResult(transfer, accountRepository.getReferenceById(transfer.getAccountId()));
+        }
+        AccountEntity account = accountRepository
+                .findForUpdateById(transfer.getAccountId())
+                .orElseThrow(() -> new IllegalStateException("transfer points to a missing account"));
+        Instant now = Instant.now(clock);
+        if (outcome == InterbankTransferOutcome.SUCCEEDED) {
+            account.settleHold(transfer.getAmount());
+            LocalDate accountingDate = businessCalendar.lockCurrentBusinessDate();
+            JournalEntryEntity entry = journalEntryRepository.save(
+                    JournalEntryEntity.interbankTransfer(account.getId(), transfer.getAmount(), now, accountingDate));
+            transfer.succeed(entry.getId(), now);
+        } else {
+            account.releaseHold(transfer.getAmount());
+            transfer.fail(now);
+        }
+        return toInterbankResult(transfer, account);
+    }
+
+    // 보내는 계좌의 송금만 보여 준다. 다른 계좌의 송금 번호면 없는 것처럼 답한다
+    @Transactional(readOnly = true)
+    public InterbankTransferResult interbankTransfer(String accountNumber, UUID transactionId) {
+        InterbankTransferEntity transfer = interbankTransferRepository
+                .findByPublicId(transactionId)
+                .orElseThrow(() -> new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND));
+        AccountEntity account = accountRepository.getReferenceById(transfer.getAccountId());
+        if (!account.getAccountNumber().equals(accountNumber)) {
+            throw new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND);
+        }
+        return toInterbankResult(transfer, account);
+    }
+
+    private static InterbankTransferResult toInterbankResult(InterbankTransferEntity transfer, AccountEntity account) {
+        return new InterbankTransferResult(
+                transfer.getPublicId(),
+                transfer.getStatus(),
+                transfer.getAmount(),
+                transfer.getRequestedAt(),
+                account.getBalance(),
+                account.getAvailableBalance());
+    }
+
     // readOnly 로 두면 nextval 이 "read-only transaction" 오류로 실패한다
     // 시퀀스 번호는 롤백돼도 되돌아가지 않아 계좌번호에 빈칸이 생길 수 있다. 정상이다
     @Transactional
@@ -181,7 +274,9 @@ public class AccountService {
         if (requesterLine == null) {
             throw new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND);
         }
-        if (original.getEntryType() == EntryType.TRANSFER && requesterLine.getSide() == Side.CREDIT) {
+        // 받은 이체는 보낸 쪽이 취소한다. 타행 송금은 상대 은행에 간 돈이라 여기서 되돌리지 않는다
+        if ((original.getEntryType() == EntryType.TRANSFER && requesterLine.getSide() == Side.CREDIT)
+                || original.getEntryType() == EntryType.INTERBANK_TRANSFER) {
             throw new BusinessException(ErrorCode.TRANSACTION_NOT_CANCELABLE);
         }
         // 원전표만 보면 되는 검사는 계좌를 잠그기 전에 한다. 거부될 요청이 계좌 락을 잡지 않게 한다
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/InterbankTransferEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/InterbankTransferEntity.java
new file mode 100644
index 0000000..df2ff4e
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/InterbankTransferEntity.java
@@ -0,0 +1,111 @@
+package com.pocketbank.account.domain;
+
+import com.pocketbank.account.InterbankTransferStatus;
+import jakarta.persistence.Column;
+import jakarta.persistence.Entity;
+import jakarta.persistence.EnumType;
+import jakarta.persistence.Enumerated;
+import jakarta.persistence.GeneratedValue;
+import jakarta.persistence.GenerationType;
+import jakarta.persistence.Id;
+import jakarta.persistence.Table;
+import java.math.BigDecimal;
+import java.time.Instant;
+import java.time.temporal.ChronoUnit;
+import java.util.UUID;
+
+// 타행 송금 한 건. 보류한 금액과 상대 은행 결과를 잇는다
+// PENDING → SUCCEEDED / FAILED / UNKNOWN, UNKNOWN → SUCCEEDED / FAILED. SUCCEEDED·FAILED 는 끝이다
+@Entity
+@Table(name = "interbank_transfers")
+class InterbankTransferEntity {
+
+    @Id
+    @GeneratedValue(strategy = GenerationType.IDENTITY)
+    private Long id;
+
+    // 상대 은행에 보내는 요청 번호이기도 하다. 다시 보내도 같은 번호라 상대가 한 번만 처리한다
+    @Column(name = "public_id", nullable = false, updatable = false)
+    private UUID publicId;
+
+    @Column(name = "account_id", nullable = false, updatable = false)
+    private Long accountId;
+
+    @Column(name = "to_bank_code", nullable = false, updatable = false, length = 3)
+    private String toBankCode;
+
+    @Column(name = "to_account_number", nullable = false, updatable = false, length = 20)
+    private String toAccountNumber;
+
+    @Column(name = "amount", nullable = false, updatable = false, precision = 19, scale = 0)
+    private BigDecimal amount;
+
+    @Enumerated(EnumType.STRING)
+    @Column(name = "status", nullable = false, length = 20)
+    private InterbankTransferStatus status;
+
+    @Column(name = "requested_at", nullable = false, updatable = false)
+    private Instant requestedAt;
+
+    @Column(name = "completed_at")
+    private Instant completedAt;
+
+    @Column(name = "journal_entry_id")
+    private Long journalEntryId;
+
+    protected InterbankTransferEntity() {}
+
+    // amount 는 계좌가 보류한 금액(AccountEntity.hold 의 반환값)이다
+    static InterbankTransferEntity request(
+            long accountId, String toBankCode, String toAccountNumber, BigDecimal amount, Instant requestedAt) {
+        InterbankTransferEntity transfer = new InterbankTransferEntity();
+        transfer.publicId = UUID.randomUUID();
+        transfer.accountId = accountId;
+        transfer.toBankCode = toBankCode;
+        transfer.toAccountNumber = toAccountNumber;
+        transfer.amount = amount;
+        transfer.status = InterbankTransferStatus.PENDING;
+        transfer.requestedAt = requestedAt.truncatedTo(ChronoUnit.MICROS); // 이유는 AccountEntity.open 과 같다
+        return transfer;
+    }
+
+    boolean isCompleted() {
+        return status == InterbankTransferStatus.SUCCEEDED || status == InterbankTransferStatus.FAILED;
+    }
+
+    // 호출하는 쪽이 이 행을 잠그고 isCompleted() 를 먼저 본다
+    void succeed(long journalEntryId, Instant completedAt) {
+        this.status = InterbankTransferStatus.SUCCEEDED;
+        this.journalEntryId = journalEntryId;
+        this.completedAt = completedAt.truncatedTo(ChronoUnit.MICROS);
+    }
+
+    void fail(Instant completedAt) {
+        this.status = InterbankTransferStatus.FAILED;
+        this.completedAt = completedAt.truncatedTo(ChronoUnit.MICROS);
+    }
+
+    void markUnknown() {
+        this.status = InterbankTransferStatus.UNKNOWN;
+    }
+
+    UUID getPublicId() {
+        return publicId;
+    }
+
+    Long getAccountId() {
+        return accountId;
+    }
+
+    BigDecimal getAmount() {
+        return amount;
+    }
+
+    InterbankTransferStatus getStatus() {
+        return status;
+    }
+
+    Instant getRequestedAt() {
+        return requestedAt;
+    }
+}
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/InterbankTransferRepository.java b/hyunsu/src/main/java/com/pocketbank/account/domain/InterbankTransferRepository.java
new file mode 100644
index 0000000..c612684
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/InterbankTransferRepository.java
@@ -0,0 +1,16 @@
+package com.pocketbank.account.domain;
+
+import jakarta.persistence.LockModeType;
+import java.util.Optional;
+import java.util.UUID;
+import org.springframework.data.jpa.repository.JpaRepository;
+import org.springframework.data.jpa.repository.Lock;
+
+interface InterbankTransferRepository extends JpaRepository<InterbankTransferEntity, Long> {
+
+    Optional<InterbankTransferEntity> findByPublicId(UUID publicId);
+
+    // 결과 반영은 송금 건 → 계좌 순서로 잠근다. 같은 송금에 결과가 동시에 와도 하나만 보류를 확정·해제한다
+    @Lock(LockModeType.PESSIMISTIC_WRITE)
+    Optional<InterbankTransferEntity> findForUpdateByPublicId(UUID publicId);
+}
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/IdempotencyStore.java b/hyunsu/src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
index b20ff75..29cf2cc 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
@@ -43,15 +43,7 @@ class IdempotencyStore {
     // 다른 트랜잭션이 선점 중이면 INSERT 가 그쪽이 끝날 때까지 기다린다(lock_timeout). 그쪽이 롤백하면 이쪽이 선점한다
     Optional<TransactionResult> claim(Scope scope, String key, Record request) {
         String requestHash = hash(request);
-        int inserted = jdbcClient
-                .sql("INSERT INTO idempotency_records (scope, idempotency_key, request_hash, created_at)"
-                        + " VALUES (:scope, :key, :hash, :createdAt) ON CONFLICT DO NOTHING")
-                .param("scope", scope.name())
-                .param("key", key)
-                .param("hash", requestHash)
-                .param("createdAt", Timestamp.from(Instant.now(clock)))
-                .update();
-        if (inserted == 1) {
+        if (insertClaim(scope, key, requestHash)) {
             return Optional.empty();
         }
         // READ COMMITTED 라 이 문장은 방금 기다린 트랜잭션이 커밋한 행을 본다
@@ -63,10 +55,57 @@ class IdempotencyStore {
                 .param("key", key)
                 .query((rs, row) -> new Stored(rs.getString("request_hash"), snapshot(rs)))
                 .single();
-        if (!stored.requestHash().equals(requestHash)) {
+        requireSameRequest(stored.requestHash(), requestHash);
+        return Optional.of(stored.snapshot());
+    }
+
+    // 타행 송금용. 결과 스냅샷 대신 송금 건 번호를 남기고 돌려준다(송금의 결과는 나중에 정해진다)
+    Optional<UUID> claimInterbankTransfer(String key, Record request) {
+        String requestHash = hash(request);
+        if (insertClaim(Scope.INTERBANK_TRANSFER, key, requestHash)) {
+            return Optional.empty();
+        }
+        StoredTransfer stored = jdbcClient
+                .sql("SELECT request_hash, interbank_transfer_id FROM idempotency_records"
+                        + " WHERE scope = :scope AND idempotency_key = :key")
+                .param("scope", Scope.INTERBANK_TRANSFER.name())
+                .param("key", key)
+                .query((rs, row) -> new StoredTransfer(
+                        rs.getString("request_hash"), rs.getObject("interbank_transfer_id", UUID.class)))
+                .single();
+        requireSameRequest(stored.requestHash(), requestHash);
+        return Optional.of(stored.transferId());
+    }
+
+    void completeInterbankTransfer(String key, UUID transferId) {
+        int updated = jdbcClient
+                .sql("UPDATE idempotency_records SET interbank_transfer_id = :transferId"
+                        + " WHERE scope = :scope AND idempotency_key = :key AND interbank_transfer_id IS NULL")
+                .param("transferId", transferId)
+                .param("scope", Scope.INTERBANK_TRANSFER.name())
+                .param("key", key)
+                .update();
+        if (updated != 1) {
+            throw new IllegalStateException("idempotency record not claimed or already completed: INTERBANK_TRANSFER");
+        }
+    }
+
+    private boolean insertClaim(Scope scope, String key, String requestHash) {
+        int inserted = jdbcClient
+                .sql("INSERT INTO idempotency_records (scope, idempotency_key, request_hash, created_at)"
+                        + " VALUES (:scope, :key, :hash, :createdAt) ON CONFLICT DO NOTHING")
+                .param("scope", scope.name())
+                .param("key", key)
+                .param("hash", requestHash)
+                .param("createdAt", Timestamp.from(Instant.now(clock)))
+                .update();
+        return inserted == 1;
+    }
+
+    private static void requireSameRequest(String storedHash, String requestHash) {
+        if (!storedHash.equals(requestHash)) {
             throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
         }
-        return Optional.of(stored.snapshot());
     }
 
     // 처음 처리한 결과를 스냅샷으로 남긴다. 비어 있는 행만 채운다: UPDATE 권한은 덮어쓰기도 허용해 이 조건이 결과를 지킨다
@@ -123,11 +162,14 @@ class IdempotencyStore {
     // 커밋된 기록에는 결과가 늘 있다. 선점과 complete() 가 한 트랜잭션이라 결과 없이 커밋되지 않는다
     private record Stored(String requestHash, TransactionResult snapshot) {}
 
+    private record StoredTransfer(String requestHash, UUID transferId) {}
+
     // 키의 범위. ck_idempotency_records_scope 와 같은 값이어야 한다
     enum Scope {
         DEPOSIT,
         WITHDRAWAL,
         TRANSFER,
-        CANCEL
+        CANCEL,
+        INTERBANK_TRANSFER
     }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java b/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
index 8acc3ee..c44fe50 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
@@ -53,6 +53,24 @@ public class AccountApi {
         return accountService.cancel(key, accountNumber, transactionNumber);
     }
 
+    // 타행 송금은 두 번 부른다. 요청(보류) → 트랜잭션 밖에서 상대 은행 호출 → 결과 반영
+    public InterbankTransferRequested requestInterbankTransfer(
+            IdempotencyKey key,
+            String fromAccountNumber,
+            String toBankCode,
+            String toAccountNumber,
+            BigDecimal amount) {
+        return accountService.requestInterbankTransfer(key, fromAccountNumber, toBankCode, toAccountNumber, amount);
+    }
+
+    public InterbankTransferResult completeInterbankTransfer(UUID transactionId, InterbankTransferOutcome outcome) {
+        return accountService.completeInterbankTransfer(transactionId, outcome);
+    }
+
+    public InterbankTransferResult interbankTransfer(String accountNumber, UUID transactionId) {
+        return accountService.interbankTransfer(accountNumber, transactionId);
+    }
+
     public TransactionPage transactions(String accountNumber, Long cursor, int size) {
         return transactionHistoryQuery.findPage(accountNumber, cursor, size);
     }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/InterbankTransferRequested.java b/hyunsu/src/main/java/com/pocketbank/account/InterbankTransferRequested.java
new file mode 100644
index 0000000..6673292
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/account/InterbankTransferRequested.java
@@ -0,0 +1,6 @@
+package com.pocketbank.account;
+
+// 타행 송금 요청(보류)의 결과. created 는 이 호출이 송금 건을 새로 만들었는지다
+// 함정: 상대 은행에는 created 인 호출만 보낸다. 같은 키로 다시 온 PENDING 은 이미 보냈을 수 있어, 다시 보내다 연결이 실패해
+// 실패로 닫으면 상대가 입금한 돈의 보류가 풀린다. 그 송금은 조회로 닫는다
+public record InterbankTransferRequested(InterbankTransferResult transfer, boolean created) {}
diff --git a/hyunsu/src/main/java/com/pocketbank/account/InterbankTransferResult.java b/hyunsu/src/main/java/com/pocketbank/account/InterbankTransferResult.java
new file mode 100644
index 0000000..214d4cd
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/account/InterbankTransferResult.java
@@ -0,0 +1,14 @@
+package com.pocketbank.account;
+
+import java.math.BigDecimal;
+import java.time.Instant;
+import java.util.UUID;
+
+// 타행 송금 한 건의 현재 상태와 보내는 계좌의 잔액. availableBalance 는 보류 금액을 뺀 지급 가능 잔액이다
+public record InterbankTransferResult(
+        UUID transactionId,
+        InterbankTransferStatus status,
+        BigDecimal amount,
+        Instant requestedAt,
+        BigDecimal balance,
+        BigDecimal availableBalance) {}
diff --git a/hyunsu/src/main/java/com/pocketbank/account/InterbankTransferStatus.java b/hyunsu/src/main/java/com/pocketbank/account/InterbankTransferStatus.java
new file mode 100644
index 0000000..0fe00ac
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/account/InterbankTransferStatus.java
@@ -0,0 +1,9 @@
+package com.pocketbank.account;
+
+// 타행 송금 상태. PENDING·UNKNOWN 이면 돈이 보류돼 있다
+public enum InterbankTransferStatus {
+    PENDING,
+    SUCCEEDED,
+    FAILED,
+    UNKNOWN
+}
diff --git a/hyunsu/src/main/java/com/pocketbank/account/InterbankTransferOutcome.java b/hyunsu/src/main/java/com/pocketbank/account/InterbankTransferOutcome.java
new file mode 100644
index 0000000..3f7c9ff
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/account/InterbankTransferOutcome.java
@@ -0,0 +1,8 @@
+package com.pocketbank.account;
+
+// 상대 은행 응답을 계정계에 반영할 결과. 응답이 없거나 해석할 수 없으면 UNKNOWN 이다(실패가 아니다)
+public enum InterbankTransferOutcome {
+    SUCCEEDED,
+    FAILED,
+    UNKNOWN
+}
```

### 계정계: 원장·한도·거래 내역

- 한도는 당행 이체(원장)와 타행 송금(송금 건, 실패 제외)을 더한다. 보내는 계좌를 잠근 뒤 세서 동시 요청이 같은 합계를 읽지 않는다

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
index ef5102c..82b8b98 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
@@ -99,6 +99,18 @@ class JournalEntryEntity {
                         new Line(LedgerAccount.CUSTOMER_DEPOSIT, toAccountId, Side.CREDIT, amount)));
     }
 
+    // 타행 송금 확정: 고객예금(부채)이 줄어 차변, 상대 은행에 줄 돈(타행환 미결제, 부채)이 늘어 대변. 현금은 차액 결제 때 나간다
+    static JournalEntryEntity interbankTransfer(
+            long accountId, BigDecimal amount, Instant postedAt, LocalDate accountingDate) {
+        return create(
+                EntryType.INTERBANK_TRANSFER,
+                postedAt,
+                accountingDate,
+                List.of(
+                        new Line(LedgerAccount.CUSTOMER_DEPOSIT, accountId, Side.DEBIT, amount),
+                        new Line(LedgerAccount.INTERBANK_PAYABLE, null, Side.CREDIT, amount)));
+    }
+
     private static JournalEntryEntity create(
             EntryType entryType, Instant postedAt, LocalDate accountingDate, List<Line> lines) {
         requireBalanced(lines);
@@ -197,7 +209,8 @@ class JournalEntryEntity {
         DEPOSIT,
         WITHDRAWAL,
         TRANSFER,
-        REVERSAL
+        REVERSAL,
+        INTERBANK_TRANSFER
     }
 
     // ck_journal_entries_status 와 같은 값. 원장에서 허용하는 UPDATE 는 POSTED → REVERSED 하나다(reverse())
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalLineEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalLineEntity.java
index 93b7ced..d49b1e4 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalLineEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalLineEntity.java
@@ -79,7 +79,8 @@ class JournalLineEntity {
     // 값을 추가하면 ledger_accounts 에 행을 넣는 마이그레이션도 함께 만든다
     enum LedgerAccount {
         CASH,
-        CUSTOMER_DEPOSIT
+        CUSTOMER_DEPOSIT,
+        INTERBANK_PAYABLE
     }
 
     enum Side {
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java b/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java
index 0206438..7bfaf34 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java
@@ -1,5 +1,6 @@
 package com.pocketbank.account.domain;
 
+import com.pocketbank.account.InterbankTransferStatus;
 import com.pocketbank.account.domain.JournalEntryEntity.EntryType;
 import com.pocketbank.account.domain.JournalEntryEntity.Status;
 import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
@@ -16,7 +17,7 @@ import java.time.ZonedDateTime;
 import org.springframework.boot.context.properties.EnableConfigurationProperties;
 import org.springframework.stereotype.Component;
 
-// 계좌당 하루 이체 한도. "오늘 보낸 합계"는 원장에서 센다
+// 계좌당 하루 이체 한도. "오늘 보낸 합계"는 당행 이체(원장)와 타행 송금(송금 건)을 더한다
 // 하루는 한국 날짜다. 저장은 UTC 라 한국 자정을 UTC 로 바꿔 범위를 잡는다. UTC 날짜로 세면 한국 새벽 0~9시 이체가 어제로 빠진다
 @Component
 @EnableConfigurationProperties(TransferLimitProperties.class)
@@ -25,6 +26,7 @@ class DailyTransferLimit {
     static final ZoneId BANK_ZONE = ZoneId.of("Asia/Seoul");
     private static final QJournalLineEntity line = QJournalLineEntity.journalLineEntity;
     private static final QJournalEntryEntity entry = QJournalEntryEntity.journalEntryEntity;
+    private static final QInterbankTransferEntity interbank = QInterbankTransferEntity.interbankTransferEntity;
 
     private final BigDecimal dailyLimit;
     private final JPAQueryFactory queryFactory;
@@ -52,7 +54,17 @@ class DailyTransferLimit {
                         entry.postedAt.goe(todayStart.toInstant()),
                         entry.postedAt.lt(todayStart.plusDays(1).toInstant()))
                 .fetchOne();
-        if (sentToday.add(amount).compareTo(dailyLimit) > 0) {
+        // 타행 송금은 보류할 때부터 센다. 결과를 기다리는 동안에도 한도를 넘겨 보내지 못한다. 실패한 송금은 돌려준다
+        BigDecimal sentToOtherBanksToday = queryFactory
+                .select(interbank.amount.sumAggregate().coalesce(BigDecimal.ZERO))
+                .from(interbank)
+                .where(
+                        interbank.accountId.eq(senderAccountId),
+                        interbank.status.ne(InterbankTransferStatus.FAILED),
+                        interbank.requestedAt.goe(todayStart.toInstant()),
+                        interbank.requestedAt.lt(todayStart.plusDays(1).toInstant()))
+                .fetchOne();
+        if (sentToday.add(sentToOtherBanksToday).add(amount).compareTo(dailyLimit) > 0) {
             throw new BusinessException(ErrorCode.DAILY_TRANSFER_LIMIT_EXCEEDED);
         }
     }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java b/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
index 5811e8d..dfbfa9e 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
@@ -87,6 +87,7 @@ public class TransactionHistoryQuery {
                         ? TransactionPage.Type.TRANSFER_OUT
                         : TransactionPage.Type.TRANSFER_IN;
             case REVERSAL -> canceledTypeOf(originalType, side);
+            case INTERBANK_TRANSFER -> TransactionPage.Type.INTERBANK_TRANSFER_OUT;
         };
     }
 
@@ -101,6 +102,7 @@ public class TransactionHistoryQuery {
                         ? TransactionPage.Type.TRANSFER_OUT_CANCELED
                         : TransactionPage.Type.TRANSFER_IN_CANCELED;
             case REVERSAL -> throw new IllegalStateException("reversal must not point to a reversal");
+            case INTERBANK_TRANSFER -> throw new IllegalStateException("interbank transfers are not reversed");
         };
     }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/TransactionPage.java b/hyunsu/src/main/java/com/pocketbank/account/TransactionPage.java
index 511ab41..77e855d 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/TransactionPage.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/TransactionPage.java
@@ -25,6 +25,7 @@ public record TransactionPage(List<Item> items, Long nextCursor) {
         DEPOSIT_CANCELED,
         WITHDRAWAL_CANCELED,
         TRANSFER_IN_CANCELED,
-        TRANSFER_OUT_CANCELED
+        TRANSFER_OUT_CANCELED,
+        INTERBANK_TRANSFER_OUT
     }
 }
```

### 대외계: 상대 은행 HTTP

- JDK HttpClient(HTTP/1.1) + `RestClient`. 연결 1초, 응답 3초(`application.yml`)
- 실패로 보는 건 두 가지뿐: 상대가 거절(REJECTED), 연결조차 안 됨(NOT_DELIVERED, 요청 바이트가 나가지 않았다)
- 함정: JDK HttpClient는 `ConnectException` 밑에 원인을 더 달아, 가장 안쪽 원인만 보면 연결 실패를 놓친다(테스트로 발견). 원인 사슬 전체를 본다
- 오류 응답 예외 메시지에는 응답 본문이 실려 상태 코드만 로그에 남긴다

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/external/ExternalBankApi.java b/hyunsu/src/main/java/com/pocketbank/external/ExternalBankApi.java
new file mode 100644
index 0000000..a0215ac
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/external/ExternalBankApi.java
@@ -0,0 +1,95 @@
+package com.pocketbank.external;
+
+import java.math.BigDecimal;
+import java.net.ConnectException;
+import java.net.http.HttpClient;
+import java.net.http.HttpConnectTimeoutException;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.boot.context.properties.EnableConfigurationProperties;
+import org.springframework.http.client.JdkClientHttpRequestFactory;
+import org.springframework.stereotype.Component;
+import org.springframework.web.client.ResourceAccessException;
+import org.springframework.web.client.RestClient;
+import org.springframework.web.client.RestClientException;
+import org.springframework.web.client.RestClientResponseException;
+
+// 대외계의 정문. 상대 은행(HTTP)에 송금을 보내고 결과를 TransferOutcome 하나로 돌려준다. 예외를 던지지 않는다
+// 함정: DB 트랜잭션 안에서 부르지 않는다. 상대가 느리면 그동안 커넥션과 계좌 잠금을 쥐어 풀이 바닥난다
+@Component
+@EnableConfigurationProperties(ExternalBankProperties.class)
+public class ExternalBankApi {
+
+    private static final Logger log = LoggerFactory.getLogger(ExternalBankApi.class);
+
+    private final RestClient restClient;
+
+    ExternalBankApi(ExternalBankProperties properties) {
+        HttpClient httpClient = HttpClient.newBuilder()
+                .version(HttpClient.Version.HTTP_1_1)
+                .connectTimeout(properties.connectTimeout())
+                .build();
+        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
+        requestFactory.setReadTimeout(properties.readTimeout());
+        this.restClient = RestClient.builder()
+                .baseUrl(properties.baseUrl())
+                .requestFactory(requestFactory)
+                .build();
+    }
+
+    // 계좌번호는 로그에 남기지 않는다. 요청 번호로 찾는다
+    public TransferOutcome send(OutboundTransfer transfer) {
+        try {
+            BankResponse response = restClient
+                    .post()
+                    .uri("/transfers")
+                    .body(new BankRequest(
+                            transfer.requestId().toString(),
+                            transfer.bankCode(),
+                            transfer.accountNumber(),
+                            transfer.amount()))
+                    .retrieve()
+                    .body(BankResponse.class);
+            TransferOutcome outcome = response == null ? TransferOutcome.UNKNOWN : outcomeOf(response.status());
+            log.info("interbank transfer sent requestId={} outcome={}", transfer.requestId(), outcome);
+            return outcome;
+        } catch (ResourceAccessException e) {
+            TransferOutcome outcome = notConnected(e) ? TransferOutcome.NOT_DELIVERED : TransferOutcome.UNKNOWN;
+            log.warn("interbank transfer io failure requestId={} outcome={}", transfer.requestId(), outcome, e);
+            return outcome;
+        } catch (RestClientResponseException e) {
+            // 5xx·4xx: 상대가 처리했는지 알 수 없다. 예외 메시지에 응답 본문(계좌번호 등)이 실려 상태 코드만 남긴다
+            log.warn("interbank transfer error status requestId={} status={}", transfer.requestId(), e.getStatusCode());
+            return TransferOutcome.UNKNOWN;
+        } catch (RestClientException e) {
+            // 해석 못 한 본문
+            log.warn(
+                    "interbank transfer unreadable response requestId={} error={}", transfer.requestId(), e.getClass());
+            return TransferOutcome.UNKNOWN;
+        }
+    }
+
+    // 연결이 안 됐으면 요청 바이트가 나가지 않았다. 연결된 뒤 끊기거나 응답을 기다리다 끝나면 모른다
+    // 함정: JDK HttpClient 는 ConnectException 밑에 원인을 더 단다. 가장 안쪽 원인만 보면 놓친다
+    private static boolean notConnected(ResourceAccessException e) {
+        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
+            if (cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException) {
+                return true;
+            }
+        }
+        return false;
+    }
+
+    private static TransferOutcome outcomeOf(String status) {
+        return switch (status) {
+            case "COMPLETED" -> TransferOutcome.COMPLETED;
+            case "REJECTED" -> TransferOutcome.REJECTED;
+            case null, default -> TransferOutcome.UNKNOWN;
+        };
+    }
+
+    // 상대 은행 HTTP 규격
+    private record BankRequest(String requestId, String bankCode, String accountNumber, BigDecimal amount) {}
+
+    private record BankResponse(String status) {}
+}
diff --git a/hyunsu/src/main/java/com/pocketbank/external/ExternalBankProperties.java b/hyunsu/src/main/java/com/pocketbank/external/ExternalBankProperties.java
new file mode 100644
index 0000000..b683343
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/external/ExternalBankProperties.java
@@ -0,0 +1,8 @@
+package com.pocketbank.external;
+
+import java.time.Duration;
+import org.springframework.boot.context.properties.ConfigurationProperties;
+
+// readTimeout 은 계좌 잠금 시간과 상관없다(호출은 트랜잭션 밖). 고객이 응답을 기다리는 상한이다
+@ConfigurationProperties(prefix = "pocketbank.external-bank")
+record ExternalBankProperties(String baseUrl, Duration connectTimeout, Duration readTimeout) {}
diff --git a/hyunsu/src/main/java/com/pocketbank/external/OutboundTransfer.java b/hyunsu/src/main/java/com/pocketbank/external/OutboundTransfer.java
new file mode 100644
index 0000000..ab1a3b9
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/external/OutboundTransfer.java
@@ -0,0 +1,7 @@
+package com.pocketbank.external;
+
+import java.math.BigDecimal;
+import java.util.UUID;
+
+// 상대 은행에 보내는 송금 요청. requestId 가 같으면 상대 은행은 한 번만 처리한다
+public record OutboundTransfer(UUID requestId, String bankCode, String accountNumber, BigDecimal amount) {}
diff --git a/hyunsu/src/main/java/com/pocketbank/external/TransferOutcome.java b/hyunsu/src/main/java/com/pocketbank/external/TransferOutcome.java
new file mode 100644
index 0000000..703d923
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/external/TransferOutcome.java
@@ -0,0 +1,10 @@
+package com.pocketbank.external;
+
+// 상대 은행 호출 결과. 실패는 상대가 거절했거나(REJECTED) 요청이 상대에 닿지 않은 것(NOT_DELIVERED)만이다
+// 함정: 응답을 못 받은 타임아웃은 UNKNOWN 이다. 상대가 이미 입금했을 수 있어 실패로 보고 돈을 풀면 두 번 나간다
+public enum TransferOutcome {
+    COMPLETED,
+    REJECTED,
+    NOT_DELIVERED,
+    UNKNOWN
+}
diff --git a/hyunsu/src/main/resources/application.yml b/hyunsu/src/main/resources/application.yml
index 410c4ca..84bfde4 100644
--- a/hyunsu/src/main/resources/application.yml
+++ b/hyunsu/src/main/resources/application.yml
@@ -63,7 +63,7 @@ sentry:
 
 pocketbank:
   transfer:
-    # 계좌당 하루(한국 날짜)에 보낼 수 있는 이체 합계(원). 출금은 넣지 않는다
+    # 계좌당 하루(한국 날짜)에 보낼 수 있는 당행 이체 + 타행 송금 합계(원). 출금은 넣지 않는다
     daily-limit: 5000000
   cursor:
     # 거래 내역 커서 암호화 키(Base64, 32바이트). 환경변수로만 준다
@@ -75,3 +75,9 @@ pocketbank:
     # 영업일 전환 주기(한국 시간). 자정 실행을 놓치거나 실패해도 10분 안에 따라잡는다
     # 이미 넘어갔으면 잠그지 않고 끝난다. 앱 시작 때도 한 번 돈다
     switch-cron: "0 */10 * * * *"
+  external-bank:
+    # 상대 은행(타행 송금). 로컬은 가짜 은행 앱
+    base-url: ${POCKETBANK_EXTERNAL_BANK_URL:http://localhost:18080}
+    connect-timeout: 1s
+    # 이 안에 응답이 없으면 결과 모름(보류 유지)이다. 실패가 아니다
+    read-timeout: 3s
```

### 채널계: 흐름과 API

- 흐름에 `@Transactional`이 없다. 상대 은행을 기다리는 동안 커넥션과 계좌 잠금을 쥐지 않는다(트랜잭션 상한 10초, 커넥션 풀 고갈)
- 결과 모름은 Sentry WARNING(fingerprint 고정)

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/InterbankTransferFlow.java b/hyunsu/src/main/java/com/pocketbank/channel/api/InterbankTransferFlow.java
new file mode 100644
index 0000000..fc72f18
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/InterbankTransferFlow.java
@@ -0,0 +1,56 @@
+package com.pocketbank.channel.api;
+
+import com.pocketbank.account.AccountApi;
+import com.pocketbank.account.IdempotencyKey;
+import com.pocketbank.account.InterbankTransferOutcome;
+import com.pocketbank.account.InterbankTransferRequested;
+import com.pocketbank.account.InterbankTransferResult;
+import com.pocketbank.external.ExternalBankApi;
+import com.pocketbank.external.OutboundTransfer;
+import com.pocketbank.external.TransferOutcome;
+import com.pocketbank.shared.ErrorReporter;
+import java.math.BigDecimal;
+import org.springframework.stereotype.Component;
+
+// 타행 송금: 계정계에 보류 → 대외계로 상대 은행 호출 → 결과를 계정계에 반영. 세 단계가 각자 커밋한다
+// 함정: 여기에 @Transactional 을 걸지 않는다. 상대 은행을 기다리는 동안 DB 커넥션과 계좌 잠금을 쥐게 된다
+// 결과 반영 전에 앱이 죽으면 송금 건이 PENDING(보류 유지)으로 남는다. 같은 멱등키로 다시 와도 다시 보내지 않고 조회로 닫는다
+@Component
+class InterbankTransferFlow {
+
+    private final AccountApi accountApi;
+    private final ExternalBankApi externalBankApi;
+    private final ErrorReporter errorReporter;
+
+    InterbankTransferFlow(AccountApi accountApi, ExternalBankApi externalBankApi, ErrorReporter errorReporter) {
+        this.accountApi = accountApi;
+        this.externalBankApi = externalBankApi;
+        this.errorReporter = errorReporter;
+    }
+
+    InterbankTransferResult transfer(
+            IdempotencyKey key,
+            String fromAccountNumber,
+            String toBankCode,
+            String toAccountNumber,
+            BigDecimal amount) {
+        InterbankTransferRequested request =
+                accountApi.requestInterbankTransfer(key, fromAccountNumber, toBankCode, toAccountNumber, amount);
+        InterbankTransferResult requested = request.transfer();
+        if (!request.created()) {
+            return requested;
+        }
+        TransferOutcome outcome = externalBankApi.send(
+                new OutboundTransfer(requested.transactionId(), toBankCode, toAccountNumber, requested.amount()));
+        InterbankTransferOutcome result =
+                switch (outcome) {
+                    case COMPLETED -> InterbankTransferOutcome.SUCCEEDED;
+                    case REJECTED, NOT_DELIVERED -> InterbankTransferOutcome.FAILED;
+                    case UNKNOWN -> InterbankTransferOutcome.UNKNOWN;
+                };
+        if (result == InterbankTransferOutcome.UNKNOWN) {
+            errorReporter.reportInterbankOutcomeUnknown();
+        }
+        return accountApi.completeInterbankTransfer(requested.transactionId(), result);
+    }
+}
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
index 6beca50..55625bc 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -4,9 +4,13 @@ import com.pocketbank.account.AccountApi;
 import com.pocketbank.account.AccountResult;
 import com.pocketbank.account.AccountStatus;
 import com.pocketbank.account.IdempotencyKey;
+import com.pocketbank.account.InterbankTransferResult;
+import com.pocketbank.account.InterbankTransferStatus;
 import com.pocketbank.account.TransactionPage;
 import com.pocketbank.account.TransactionResult;
 import com.pocketbank.shared.ApiResponse;
+import com.pocketbank.shared.BusinessException;
+import com.pocketbank.shared.ErrorCode;
 import jakarta.validation.Valid;
 import jakarta.validation.constraints.Max;
 import jakarta.validation.constraints.Min;
@@ -17,6 +21,7 @@ import java.time.Instant;
 import java.util.List;
 import java.util.UUID;
 import org.springframework.http.HttpStatus;
+import org.springframework.http.ResponseEntity;
 import org.springframework.web.bind.annotation.GetMapping;
 import org.springframework.web.bind.annotation.PathVariable;
 import org.springframework.web.bind.annotation.PostMapping;
@@ -37,10 +42,12 @@ class AccountController {
     static final String IDEMPOTENCY_KEY_FORMAT = "[A-Za-z0-9_-]{1,255}";
 
     private final AccountApi accountApi;
+    private final InterbankTransferFlow interbankTransferFlow;
     private final CursorCodec cursorCodec;
 
-    AccountController(AccountApi accountApi, CursorCodec cursorCodec) {
+    AccountController(AccountApi accountApi, InterbankTransferFlow interbankTransferFlow, CursorCodec cursorCodec) {
         this.accountApi = accountApi;
+        this.interbankTransferFlow = interbankTransferFlow;
         this.cursorCodec = cursorCodec;
     }
 
@@ -78,6 +85,32 @@ class AccountController {
                 new IdempotencyKey(idempotencyKey), accountNumber, request.toAccountNumber(), request.amount())));
     }
 
+    // 성공 200, 결과를 아직 모르면 202(돈은 보류, 조회로 확인), 상대 은행이 처리하지 못했으면 422(보류 해제)
+    @PostMapping("/{accountNumber}/interbank-transfers")
+    ResponseEntity<ApiResponse<InterbankTransferResponse>> interbankTransfer(
+            @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
+            @PathVariable @ValidAccountNumber String accountNumber,
+            @Valid @RequestBody InterbankTransferRequest request) {
+        InterbankTransferResult result = interbankTransferFlow.transfer(
+                new IdempotencyKey(idempotencyKey),
+                accountNumber,
+                request.toBankCode(),
+                request.toAccountNumber(),
+                request.amount());
+        if (result.status() == InterbankTransferStatus.FAILED) {
+            throw new BusinessException(ErrorCode.INTERBANK_TRANSFER_REJECTED);
+        }
+        HttpStatus status = result.status() == InterbankTransferStatus.SUCCEEDED ? HttpStatus.OK : HttpStatus.ACCEPTED;
+        return ResponseEntity.status(status).body(ApiResponse.success(InterbankTransferResponse.from(result)));
+    }
+
+    @GetMapping("/{accountNumber}/interbank-transfers/{transactionId}")
+    ApiResponse<InterbankTransferResponse> interbankTransferStatus(
+            @PathVariable @ValidAccountNumber String accountNumber, @PathVariable UUID transactionId) {
+        return ApiResponse.success(
+                InterbankTransferResponse.from(accountApi.interbankTransfer(accountNumber, transactionId)));
+    }
+
     @PostMapping("/{accountNumber}/suspend")
     ApiResponse<AccountResponse> suspend(@PathVariable @ValidAccountNumber String accountNumber) {
         return ApiResponse.success(AccountResponse.from(accountApi.suspend(accountNumber)));
@@ -126,6 +159,47 @@ class AccountController {
             @NotNull @ValidAccountNumber String toAccountNumber,
             @NotNull BigDecimal amount) {}
 
+    // 은행 코드는 숫자 세 자리. 받는 계좌가 실제로 있는지는 상대 은행이 판단한다
+    record InterbankTransferRequest(
+            @NotNull @Pattern(regexp = "[0-9]{3}") String toBankCode,
+            @NotNull @ValidAccountNumber String toAccountNumber,
+            @NotNull BigDecimal amount) {}
+
+    record InterbankTransferResponse(
+            UUID transactionId,
+            Status status,
+            BigDecimal amount,
+            Instant requestedAt,
+            BigDecimal balance,
+            BigDecimal availableBalance) {
+
+        static InterbankTransferResponse from(InterbankTransferResult result) {
+            return new InterbankTransferResponse(
+                    result.transactionId(),
+                    Status.from(result.status()),
+                    result.amount(),
+                    result.requestedAt(),
+                    result.balance(),
+                    result.availableBalance());
+        }
+
+        enum Status {
+            PENDING,
+            SUCCEEDED,
+            FAILED,
+            UNKNOWN;
+
+            static Status from(InterbankTransferStatus status) {
+                return switch (status) {
+                    case PENDING -> PENDING;
+                    case SUCCEEDED -> SUCCEEDED;
+                    case FAILED -> FAILED;
+                    case UNKNOWN -> UNKNOWN;
+                };
+            }
+        }
+    }
+
     // API 전용 enum 을 둔다. 계정계 enum 을 그대로 실으면 상수 이름을 바꿀 때 JSON 값이 함께 바뀐다
     record AccountResponse(
             String accountNumber, String ownerName, BigDecimal balance, Status status, Instant openedAt) {
@@ -188,7 +262,8 @@ class AccountController {
             DEPOSIT_CANCELED,
             WITHDRAWAL_CANCELED,
             TRANSFER_IN_CANCELED,
-            TRANSFER_OUT_CANCELED;
+            TRANSFER_OUT_CANCELED,
+            INTERBANK_TRANSFER_OUT;
 
             static Type from(TransactionPage.Type type) {
                 return switch (type) {
@@ -200,6 +275,7 @@ class AccountController {
                     case WITHDRAWAL_CANCELED -> WITHDRAWAL_CANCELED;
                     case TRANSFER_IN_CANCELED -> TRANSFER_IN_CANCELED;
                     case TRANSFER_OUT_CANCELED -> TRANSFER_OUT_CANCELED;
+                    case INTERBANK_TRANSFER_OUT -> INTERBANK_TRANSFER_OUT;
                 };
             }
         }
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
index 5e17059..700f787 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -31,6 +31,8 @@ public enum ErrorCode {
     // 거래 취소. 422 인 이유는 INVALID_STATUS_TRANSITION 과 같다
     TRANSACTION_ALREADY_CANCELED(HttpStatus.UNPROCESSABLE_CONTENT, "이미 취소된 거래입니다"),
     TRANSACTION_NOT_CANCELABLE(HttpStatus.UNPROCESSABLE_CONTENT, "취소할 수 없는 거래입니다"),
+    // 상대 은행이 거절했거나 요청이 닿지 않았다. 보류는 풀렸다. 거절 이유(상대 계좌 사정)는 알리지 않는다
+    INTERBANK_TRANSFER_REJECTED(HttpStatus.UNPROCESSABLE_CONTENT, "받는 은행에서 송금을 처리하지 못했습니다"),
     CANCEL_PERIOD_EXPIRED(HttpStatus.UNPROCESSABLE_CONTENT, "거래한 영업일에만 취소할 수 있습니다"),
     // 이체 취소가 받은 계좌 때문에(잔액 부족, 정지·해지) 거부됐다. 이유를 나누지 않는다. 상대 계좌의 잔액·상태가 새어 나간다
     TRANSFER_CANCEL_REJECTED_BY_RECEIVER(HttpStatus.UNPROCESSABLE_CONTENT, "받은 계좌 사정으로 이체를 취소할 수 없습니다"),
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
index b1ec7c1..6c4ed62 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
@@ -59,6 +59,13 @@ public class ErrorReporter {
         });
     }
 
+    // 타행 송금 결과 모름. 돈은 보류돼 있고 조회로 닫아야 한다. 어느 송금인지는 로그에 요청 번호로 남는다
+    public void reportInterbankOutcomeUnknown() {
+        scopes.captureMessage("interbank transfer outcome unknown", SentryLevel.WARNING, scope -> {
+            scope.setFingerprint(List.of("interbank-outcome-unknown"));
+        });
+    }
+
     // 다음 해 휴일 마이그레이션 누락. 돈이 틀어지진 않지만 휴일 거래의 회계일이 어긋나 WARNING 으로 보낸다
     public void reportMissingHolidays(int year) {
         scopes.captureMessage("holidays missing for next year", SentryLevel.WARNING, scope -> {
diff --git a/hyunsu/build.gradle.kts b/hyunsu/build.gradle.kts
index 49877d0..bb0b248 100644
--- a/hyunsu/build.gradle.kts
+++ b/hyunsu/build.gradle.kts
@@ -55,6 +55,8 @@ dependencies {
     annotationProcessor("io.github.openfeign.querydsl:querydsl-apt:$querydslVersion:jpa")
     testImplementation("org.springframework.modulith:spring-modulith-starter-test")
     testImplementation("org.awaitility:awaitility")
+    // 상대 은행 HTTP 를 흉내 낸다(지연·실패·끊김). standalone 은 Jetty 등을 감춰 Boot 의존성과 섞이지 않는다
+    testImplementation("org.wiremock:wiremock-standalone:3.13.1")
     testRuntimeOnly("org.junit.platform:junit-platform-launcher")
 }
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `InterbankTransferServiceTest` (새) | 보류만 하고 원장 그대로, 보류한 돈은 출금·당행 이체·입금 취소에 못 씀, 성공 확정 전표·대사, 실패 해제, 결과 모름 유지 뒤 확정, 끝난 송금에 늦은 결과 무시, 같은 키 재요청(created=false), 한도 3개, 타행 송금 전표 취소 불가, 다른 계좌 조회 불가 |
| `AccountConcurrencyTest` | 잔액 1,000원에 700원 타행 송금·출금 8건 동시 → 1건만 성공, 같은 송금에 성공·실패 8건 동시 → 한 번만 반영 |
| `ExternalBankApiTest` (새, WireMock) | 완료·거절·응답 지연·5xx·연결 끊김·모르는 값·연결 실패 |
| `InterbankTransferFlowTest` (새) | 호출 중 트랜잭션 없음, 결과 모름 보류 유지 + 알림, 연결 실패 → 해제, 같은 키 재요청은 다시 안 보냄, 결과 반영 전 멈춘 송금을 같은 키로 다시 요청해도 안 보내고 보류 유지 |
| `InterbankTransferControllerTest` (새, HTTP + WireMock) | 200 + 거래 내역, 늦으면 202 + 상태 조회, 거절 422 + 보류 해제, 은행 코드 형식 400 |
| `DailyClosingTest`, `JournalTableConstraintTest` | 새 계정과목 `INTERBANK_PAYABLE` 행 |
| `AccountResponseMappingTest` | `INTERBANK_TRANSFER_OUT`, 송금 상태 API 값 |
| `AccountControllerErrorTest` | 컨트롤러 생성자에 흐름 빈(가짜) |
| `TestAccounts` | 커밋된 계좌를 지울 때 송금 건과 그 멱등 기록도 지운다 |

## 검증

- `./gradlew check` 종료 코드 0, 테스트 520개 통과
- 재현 → 수정
  - 보류한 돈을 다시 출금: 보류 전에는 막을 장치가 없다 → `INSUFFICIENT_BALANCE`
  - 리뷰 MUST FIX: 결과 반영 전에 멈춘 송금을 같은 키로 다시 요청 → 다시 보내다 연결 실패 → FAILED로 보류 해제(상대는 이미 입금). 테스트로 재현(FAILED) → `created`인 호출만 보내게 고친 뒤 PENDING·보류 유지
- 돌연변이(모두 잡힘, 되돌림)

  | 바꾼 것 | 잡은 테스트 |
  |---|---|
  | 출금을 잔액으로 검사 | 보류한 돈 출금·이체·취소 테스트 |
  | 끝난 송금 확인 제거 | 늦은 결과 테스트, 성공·실패 동시 테스트 |
  | 흐름에 `@Transactional` | 호출 중 트랜잭션 없음 테스트 |
  | 결과 모름을 실패로 | 흐름·HTTP 결과 모름 테스트 |
  | 한도에서 타행 송금 제외 | 한도 테스트 2개 |
  | 연결 실패를 결과 모름으로 | 연결 실패 테스트 |

- 서브 에이전트 리뷰
  - MUST FIX 1: 위 재전송 문제 → 반영
  - SHOULD IMPROVE 2: 오류 로그의 응답 본문 → 상태 코드만 남기게 반영. 4xx를 모두 결과 모름으로 보는 것 → 상대 은행 규격을 정하는 다음 기능에서
  - ALTERNATIVE: 계좌 응답에 지급 가능 잔액, `held_amount` 기본값 지우기, 보류 전용 테이블
  - KEEP: 잠금 순서·데드락 없음, 두 번 확정·해제 없음, 한도 경합 없음, 계좌 상태, 대사·시산표·마감, 스키마 CHECK와 권한

## 바뀐 파일

- 마이그레이션: `V23__create_interbank_transfers.sql`
- 계정계: `AccountEntity`, `AccountRepository`, `AccountService`, `AccountApi`, `IdempotencyStore`, `JournalEntryEntity`, `JournalLineEntity`, `DailyTransferLimit`, `TransactionHistoryQuery`, `TransactionPage`, 새 `InterbankTransferEntity`·`InterbankTransferRepository`·`InterbankTransferRequested`·`InterbankTransferResult`·`InterbankTransferStatus`·`InterbankTransferOutcome`
- 대외계: 새 `ExternalBankApi`, `ExternalBankProperties`, `OutboundTransfer`, `TransferOutcome`
- 채널계: `AccountController`, 새 `InterbankTransferFlow`
- 공통: `ErrorCode`, `ErrorReporter`, `application.yml`, `build.gradle.kts`(WireMock)
- 테스트: 위 표
- 문서: `docs/changes/13-interbank-transfer-1.md`, `ROADMAP.md`

## 남은 작업

- 다음 기능: PENDING·UNKNOWN 송금을 상태 조회로 닫기(14). 오래된 PENDING 알림, 끝까지 모르면 수동 확인, 상대 은행 규격(4xx 의미, 조회 API)과 로컬 가짜 은행 앱
- 15 반환 보상(확정 뒤 상대 은행이 돌려보낸 돈)
- 미뤄 둔 것: 계좌 응답의 지급 가능 잔액, 우리 은행 코드로 보내는 타행 송금 거부, 타행환 미결제의 차액 결제(정산 대사)
