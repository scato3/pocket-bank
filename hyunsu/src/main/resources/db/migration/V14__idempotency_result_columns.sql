-- 멱등 기록의 결과를 정형 컬럼으로 저장한다. 처음 처리했을 때 돌려준 거래 결과의 스냅샷이다
-- 결과를 앱의 반환 객체(JSON)로 저장하면 그 타입의 필드 이름을 바꾸는 것만으로 저장 형식이 바뀌고, 이미 저장된 기록은 조용히 null 로 읽힌다
-- 컬럼으로 두면 형식은 마이그레이션으로만 바뀌고, 상태별 필수값은 DB 가 지킨다
-- 기존 result(JSONB)는 이 변경 전에 저장된 기록을 읽기 위해서만 남긴다. 기존 기록과 원장은 고치거나 지우지 않는다
-- 멱등 기록은 금융 거래가 두 번 실행되지 않게 막는 기록이다. 지우면 그 키의 재시도가 새 거래로 처리된다
ALTER TABLE idempotency_records
    -- 이번 거래의 전표 번호. 원장에 없는 번호를 가리키지 못한다(FK). 값이 같은지(기장 시각 등)까지는 FK 가 보장하지 않는다
    ADD COLUMN transaction_id          UUID,
    -- 취소한 원거래의 전표 번호. 취소일 때만 있다
    ADD COLUMN original_transaction_id UUID,
    ADD COLUMN posted_at               TIMESTAMPTZ,
    -- 거래 직후 계좌 상태. 지금 계좌 행을 다시 읽으면 그 뒤 거래가 반영돼 처음 응답과 달라진다
    ADD COLUMN account_number          VARCHAR(20),
    ADD COLUMN owner_name              VARCHAR(50),
    ADD COLUMN balance_after           NUMERIC(19, 0),
    ADD COLUMN account_status          VARCHAR(20),
    ADD COLUMN account_opened_at       TIMESTAMPTZ,
    ADD CONSTRAINT fk_idempotency_records_transaction
        FOREIGN KEY (transaction_id) REFERENCES journal_entries (public_id),
    ADD CONSTRAINT fk_idempotency_records_original_transaction
        FOREIGN KEY (original_transaction_id) REFERENCES journal_entries (public_id),
    ADD CONSTRAINT ck_idempotency_records_account_status
        CHECK (account_status IN ('ACTIVE', 'SUSPENDED', 'CLOSED')),
    -- 행은 세 상태 중 하나다
    --   선점: 결과가 없다(result 와 새 컬럼 모두 비어 있음). 같은 트랜잭션 안에서 채우므로 커밋되면 버그다
    --   이 변경 전 기록: result(JSONB)만 있다
    --   새 완료 기록: 새 컬럼만 있고 필수값이 모두 있다. 취소면 원거래 번호가 있고, 취소가 아니면 없다
    ADD CONSTRAINT ck_idempotency_records_result_state CHECK (
        (transaction_id IS NULL AND original_transaction_id IS NULL AND posted_at IS NULL
            AND account_number IS NULL AND owner_name IS NULL AND balance_after IS NULL
            AND account_status IS NULL AND account_opened_at IS NULL)
        OR
        (result IS NULL AND transaction_id IS NOT NULL AND posted_at IS NOT NULL
            AND account_number IS NOT NULL AND owner_name IS NOT NULL AND balance_after IS NOT NULL
            AND account_status IS NOT NULL AND account_opened_at IS NOT NULL
            AND (scope = 'CANCEL') = (original_transaction_id IS NOT NULL))
    );

-- 앱 계정은 선점 칸만 넣고 결과는 새 컬럼에만 채운다. result 는 이제 읽기만 해 INSERT·UPDATE 로 쓸 수 없게 한다
-- (V13 의 INSERT 는 테이블 단위라 result 도 넣을 수 있었다)
-- 채운 결과를 덮어쓰지 못하게 하는 건 권한이 아니라 complete() 의 조건(비어 있는 행만)이다. 컬럼 UPDATE 권한은 덮어쓰기도 허용한다
REVOKE UPDATE (result) ON idempotency_records FROM pocketbank_app;
REVOKE INSERT ON idempotency_records FROM pocketbank_app;
GRANT INSERT (scope, idempotency_key, request_hash, created_at) ON idempotency_records TO pocketbank_app;
GRANT UPDATE (transaction_id, original_transaction_id, posted_at, account_number, owner_name, balance_after,
              account_status, account_opened_at) ON idempotency_records TO pocketbank_app;
