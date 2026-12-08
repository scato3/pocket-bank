-- 송금 한 건. public_id 는 상대 은행에 보내는 요청 번호이자 계정계 보류 번호다(같은 번호로 다시 보내면 한 번만 처리된다)
-- REQUESTED(멱등키 선점, 보류 전) → PENDING(보류됨, 결과 기다림) → SUCCEEDED / FAILED / UNKNOWN → MANUAL_REVIEW
-- 계좌·보류는 계정계 DB 에 있다. 외래 키로 잇지 않고 계좌번호·보류 번호로만 가리킨다
CREATE TABLE interbank_transfers (
    id                  BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    public_id           UUID           NOT NULL,
    idempotency_key     VARCHAR(255)   NOT NULL,
    request_hash        VARCHAR(64)    NOT NULL,
    from_account_number VARCHAR(20)    NOT NULL,
    to_bank_code        VARCHAR(3)     NOT NULL,
    to_account_number   VARCHAR(20)    NOT NULL,
    -- 보류가 정한 원 단위 금액. 보류 전(REQUESTED)과 보류 없이 닫힌 송금(FAILED)은 없다
    amount              NUMERIC(19, 0),
    status              VARCHAR(20)    NOT NULL,
    requested_at        TIMESTAMPTZ    NOT NULL,
    completed_at        TIMESTAMPTZ,
    CONSTRAINT uq_interbank_transfers_public_id UNIQUE (public_id),
    CONSTRAINT uq_interbank_transfers_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT ck_interbank_transfers_request_hash CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_interbank_transfers_amount_positive CHECK (amount > 0),
    CONSTRAINT ck_interbank_transfers_amount_after_hold CHECK (status IN ('REQUESTED', 'FAILED') OR amount IS NOT NULL),
    CONSTRAINT ck_interbank_transfers_status
        CHECK (status IN ('REQUESTED', 'PENDING', 'SUCCEEDED', 'FAILED', 'UNKNOWN', 'MANUAL_REVIEW')),
    CONSTRAINT ck_interbank_transfers_completed CHECK ((status IN ('SUCCEEDED', 'FAILED')) = (completed_at IS NOT NULL))
);

-- 복구 작업이 끝나지 않은 송금을 오래된 순으로 찾는다. 끝난 송금이 쌓여도 이 인덱스는 커지지 않는다
CREATE INDEX ix_interbank_transfers_open ON interbank_transfers (requested_at)
    WHERE status IN ('REQUESTED', 'PENDING', 'UNKNOWN', 'MANUAL_REVIEW');

-- 앱 계정은 상태·금액만 바꾼다. 보류가 거절된 REQUESTED 송금 건은 지워 같은 키로 다시 처리할 수 있게 한다
GRANT SELECT, INSERT, DELETE ON interbank_transfers TO pocketbank_interbank_app;
GRANT UPDATE (status, completed_at, amount) ON interbank_transfers TO pocketbank_interbank_app;
