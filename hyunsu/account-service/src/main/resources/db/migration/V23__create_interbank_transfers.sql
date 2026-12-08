-- 타행 송금: 보류 금액, 송금 건, 타행환 미결제 계정

-- 결과를 기다리는 송금이 묶어 둔 금액. 지급 가능 잔액 = balance - held_amount
ALTER TABLE accounts
    ADD COLUMN held_amount NUMERIC(19, 0) NOT NULL DEFAULT 0,
    ADD CONSTRAINT ck_accounts_held_amount CHECK (held_amount >= 0 AND held_amount <= balance);

GRANT UPDATE (held_amount) ON accounts TO pocketbank_app;

-- 확정된 타행 송금은 상대 은행에 줄 돈이다. 기관 간 차액 결제 때 실제로 나간다
INSERT INTO ledger_accounts (code, name, account_type, normal_side) VALUES
    ('INTERBANK_PAYABLE', '타행환 미결제', 'LIABILITY', 'CREDIT');

ALTER TABLE journal_entries DROP CONSTRAINT ck_journal_entries_entry_type;
ALTER TABLE journal_entries
    ADD CONSTRAINT ck_journal_entries_entry_type
        CHECK (entry_type IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER', 'REVERSAL', 'INTERBANK_TRANSFER'));

-- 송금 한 건. public_id 는 상대 은행에 보내는 요청 번호이기도 하다(같은 번호로 다시 보내면 상대가 한 번만 처리한다)
-- PENDING(보류, 결과 기다림) → SUCCEEDED(보류 확정, 전표) / FAILED(보류 해제) / UNKNOWN(보류 유지) → SUCCEEDED / FAILED
CREATE TABLE interbank_transfers (
    id                  BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    public_id           UUID           NOT NULL,
    account_id          BIGINT         NOT NULL,
    to_bank_code        VARCHAR(3)     NOT NULL,
    to_account_number   VARCHAR(20)    NOT NULL,
    amount              NUMERIC(19, 0) NOT NULL,
    status              VARCHAR(20)    NOT NULL,
    requested_at        TIMESTAMPTZ    NOT NULL,
    completed_at        TIMESTAMPTZ,
    journal_entry_id    BIGINT,
    CONSTRAINT uq_interbank_transfers_public_id UNIQUE (public_id),
    CONSTRAINT fk_interbank_transfers_account FOREIGN KEY (account_id) REFERENCES accounts (id),
    CONSTRAINT fk_interbank_transfers_journal_entry FOREIGN KEY (journal_entry_id) REFERENCES journal_entries (id),
    CONSTRAINT ck_interbank_transfers_amount_positive CHECK (amount > 0),
    CONSTRAINT ck_interbank_transfers_status CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'UNKNOWN')),
    CONSTRAINT ck_interbank_transfers_entry CHECK ((status = 'SUCCEEDED') = (journal_entry_id IS NOT NULL)),
    CONSTRAINT ck_interbank_transfers_completed CHECK ((status IN ('SUCCEEDED', 'FAILED')) = (completed_at IS NOT NULL))
);

-- 한도 집계(계좌의 그날 송금 합계)
CREATE INDEX ix_interbank_transfers_account ON interbank_transfers (account_id, requested_at);

GRANT SELECT, INSERT ON interbank_transfers TO pocketbank_app;
GRANT UPDATE (status, completed_at, journal_entry_id) ON interbank_transfers TO pocketbank_app;

-- 타행 송금의 멱등 기록은 전표가 아니라 송금 건을 가리킨다(요청 때는 전표가 없다). 결과는 송금 건의 지금 상태를 읽는다
ALTER TABLE idempotency_records
    ADD COLUMN interbank_transfer_id UUID,
    ADD CONSTRAINT fk_idempotency_records_interbank_transfer
        FOREIGN KEY (interbank_transfer_id) REFERENCES interbank_transfers (public_id),
    DROP CONSTRAINT ck_idempotency_records_scope,
    ADD CONSTRAINT ck_idempotency_records_scope
        CHECK (scope IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER', 'CANCEL', 'INTERBANK_TRANSFER')),
    DROP CONSTRAINT ck_idempotency_records_result_state,
    -- 선점(결과 없음) / 거래 완료(전표 결과 스냅샷) / 타행 송금 완료(송금 건 번호만)
    ADD CONSTRAINT ck_idempotency_records_result_state CHECK (
        (transaction_id IS NULL AND original_transaction_id IS NULL AND posted_at IS NULL
            AND account_number IS NULL AND owner_name IS NULL AND balance_after IS NULL
            AND account_status IS NULL AND account_opened_at IS NULL AND interbank_transfer_id IS NULL)
        OR
        (scope <> 'INTERBANK_TRANSFER' AND interbank_transfer_id IS NULL
            AND transaction_id IS NOT NULL AND posted_at IS NOT NULL
            AND account_number IS NOT NULL AND owner_name IS NOT NULL AND balance_after IS NOT NULL
            AND account_status IS NOT NULL AND account_opened_at IS NOT NULL
            AND (scope = 'CANCEL') = (original_transaction_id IS NOT NULL))
        OR
        (scope = 'INTERBANK_TRANSFER' AND interbank_transfer_id IS NOT NULL
            AND transaction_id IS NULL AND original_transaction_id IS NULL AND posted_at IS NULL
            AND account_number IS NULL AND owner_name IS NULL AND balance_after IS NULL
            AND account_status IS NULL AND account_opened_at IS NULL)
    );

GRANT UPDATE (interbank_transfer_id) ON idempotency_records TO pocketbank_app;
