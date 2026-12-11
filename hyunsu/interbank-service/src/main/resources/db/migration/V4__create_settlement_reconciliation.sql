-- 상대 은행 정산 파일에 실린 완료 송금 한 줄. 정산일 작업이 파일을 검사한 뒤 싣는다
CREATE TABLE settlement_lines (
    settlement_date DATE           NOT NULL,
    request_id      UUID           NOT NULL,
    amount          NUMERIC(19, 0) NOT NULL,
    CONSTRAINT pk_settlement_lines PRIMARY KEY (settlement_date, request_id),
    CONSTRAINT ck_settlement_lines_amount_positive CHECK (amount > 0)
);

-- 정산 파일과 우리 송금 건이 다른 것. 기록과 알림만 하고 돈은 움직이지 않는다. 사람이 확인한다
-- MISSING_IN_BANK: 우리는 SUCCEEDED 인데 파일에 없다
-- NOT_IN_OURS: 파일에 있는데 그날 우리 송금 건에 없다
-- NOT_SUCCEEDED_IN_OURS: 파일에 있는데 우리는 SUCCEEDED 가 아니다(our_status)
-- AMOUNT_DIFFERS: 둘 다 완료인데 금액이 다르다
CREATE TABLE settlement_mismatches (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    settlement_date DATE           NOT NULL,
    request_id      UUID           NOT NULL,
    kind            VARCHAR(30)    NOT NULL,
    our_status      VARCHAR(20),
    our_amount      NUMERIC(19, 0),
    bank_amount     NUMERIC(19, 0),
    detected_at     TIMESTAMPTZ    NOT NULL,
    CONSTRAINT uq_settlement_mismatches UNIQUE (settlement_date, request_id),
    CONSTRAINT ck_settlement_mismatches_kind
        CHECK (kind IN ('MISSING_IN_BANK', 'NOT_IN_OURS', 'NOT_SUCCEEDED_IN_OURS', 'AMOUNT_DIFFERS'))
);

-- 대사 기록은 쌓기만 한다
GRANT SELECT, INSERT ON settlement_lines, settlement_mismatches TO pocketbank_interbank_app;
