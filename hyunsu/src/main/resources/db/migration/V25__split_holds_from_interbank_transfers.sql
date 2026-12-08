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
