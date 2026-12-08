-- 멱등 결과를 JSON(result)으로 저장한 기록은 운영에 없다(운영 배포 전이고, 로컬·테스트 DB 의 멱등 기록도 0건이었다)
-- 읽을 일이 없는 칸이라 지우고, 행의 상태를 선점(결과 없음)과 완료(필수값 모두 있음) 둘로 줄인다
ALTER TABLE idempotency_records
    DROP CONSTRAINT ck_idempotency_records_result_state,
    DROP COLUMN result,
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
