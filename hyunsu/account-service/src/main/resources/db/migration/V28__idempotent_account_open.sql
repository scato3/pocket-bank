-- 계좌 개설도 멱등키로 받는다. 개설 결과에는 전표가 없어 계좌 칸만 채운다
ALTER TABLE idempotency_records
    DROP CONSTRAINT ck_idempotency_records_scope,
    ADD CONSTRAINT ck_idempotency_records_scope
        CHECK (scope IN ('OPEN', 'DEPOSIT', 'WITHDRAWAL', 'TRANSFER', 'CANCEL')),
    DROP CONSTRAINT ck_idempotency_records_result_state,
    ADD CONSTRAINT ck_idempotency_records_result_state CHECK (
        (transaction_id IS NULL AND original_transaction_id IS NULL AND posted_at IS NULL
            AND account_number IS NULL AND owner_name IS NULL AND balance_after IS NULL
            AND account_status IS NULL AND account_opened_at IS NULL)
        OR
        (account_number IS NOT NULL AND owner_name IS NOT NULL AND balance_after IS NOT NULL
            AND account_status IS NOT NULL AND account_opened_at IS NOT NULL
            AND (scope = 'OPEN') = (transaction_id IS NULL)
            AND (scope = 'OPEN') = (posted_at IS NULL)
            AND (scope = 'CANCEL') = (original_transaction_id IS NOT NULL))
    );
