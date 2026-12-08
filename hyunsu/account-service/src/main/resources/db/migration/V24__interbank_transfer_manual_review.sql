-- 조회를 계속해도 결과를 모르는 송금은 사람이 확인한다. 보류는 그대로 두고, 조회도 계속해 결과가 나오면 닫는다
ALTER TABLE interbank_transfers DROP CONSTRAINT ck_interbank_transfers_status;
ALTER TABLE interbank_transfers
    ADD CONSTRAINT ck_interbank_transfers_status
        CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'UNKNOWN', 'MANUAL_REVIEW'));

-- 복구 작업이 끝나지 않은 송금을 오래된 순으로 찾는다. 끝난 송금이 쌓여도 이 인덱스는 커지지 않는다
CREATE INDEX ix_interbank_transfers_open ON interbank_transfers (requested_at)
    WHERE status IN ('PENDING', 'UNKNOWN', 'MANUAL_REVIEW');
