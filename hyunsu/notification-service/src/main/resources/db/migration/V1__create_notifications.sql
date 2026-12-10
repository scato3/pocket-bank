-- 받은 거래 이벤트(거래 번호가 PK)
CREATE TABLE received_transactions (
    transaction_id   UUID        NOT NULL,
    transaction_type VARCHAR(30) NOT NULL,
    posted_at        TIMESTAMPTZ NOT NULL,
    received_at      TIMESTAMPTZ NOT NULL,
    CONSTRAINT pk_received_transactions PRIMARY KEY (transaction_id)
);

-- 계좌별 알림. 받은 거래 하나에 돈이 움직인 고객 계좌마다 한 줄
CREATE TABLE notifications (
    id             BIGINT GENERATED ALWAYS AS IDENTITY,
    transaction_id UUID           NOT NULL,
    account_number VARCHAR(20)    NOT NULL,
    direction      VARCHAR(3)     NOT NULL,
    amount         NUMERIC(19, 0) NOT NULL,
    created_at     TIMESTAMPTZ    NOT NULL,
    CONSTRAINT pk_notifications PRIMARY KEY (id),
    CONSTRAINT fk_notifications_transaction
        FOREIGN KEY (transaction_id) REFERENCES received_transactions (transaction_id),
    CONSTRAINT ck_notifications_direction CHECK (direction IN ('IN', 'OUT')),
    CONSTRAINT ck_notifications_amount_positive CHECK (amount > 0)
);

CREATE INDEX ix_notifications_transaction ON notifications (transaction_id);

GRANT SELECT, INSERT ON received_transactions, notifications TO pocketbank_notification_app;
