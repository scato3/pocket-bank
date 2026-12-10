-- 거래 이벤트 누락 대사가 어디까지 확인했는지(전표 posted_at). 한 행만 둔다
CREATE TABLE transaction_event_reconciliation (
    id            SMALLINT    NOT NULL DEFAULT 1,
    checked_until TIMESTAMPTZ NOT NULL,
    CONSTRAINT pk_transaction_event_reconciliation PRIMARY KEY (id),
    CONSTRAINT ck_transaction_event_reconciliation_single CHECK (id = 1)
);

-- 이 마이그레이션 뒤의 거래부터 본다. 그 전 거래는 이벤트를 보낸 적이 없다
INSERT INTO transaction_event_reconciliation (id, checked_until) VALUES (1, now());

GRANT SELECT ON transaction_event_reconciliation TO pocketbank_app;
GRANT UPDATE (checked_until) ON transaction_event_reconciliation TO pocketbank_app;
