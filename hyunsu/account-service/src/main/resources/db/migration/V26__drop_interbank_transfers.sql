-- 송금 건은 대외계 서비스(interbank-service)의 DB 로 간다. 계정계에는 보류(payment_holds)만 남는다
-- 함정: 송금 건 데이터는 옮기지 않는다. 끝나지 않은 송금이 남은 채 지우면 그 보류(HELD)를 닫을 쪽이 없어진다. 남아 있으면 멈춘다
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM interbank_transfers WHERE status NOT IN ('SUCCEEDED', 'FAILED')) THEN
        RAISE EXCEPTION 'open interbank transfers remain; close them before splitting the database';
    END IF;
END $$;

DROP TABLE interbank_transfers;
