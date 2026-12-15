-- 송금을 요청한 고객(채널계 users.id). 상태 조회·같은 멱등키 재요청은 이 고객만 받는다
-- NOT NULL 을 걸지 않는다. 이 열이 생기기 전 송금 건은 NULL 로 남아 고객에게 보이지 않고, 복구 작업은 상태를 바꿔 닫는다
-- (CHECK … NOT VALID 는 그 상태 UPDATE 를 막는다)
ALTER TABLE interbank_transfers ADD COLUMN customer_id UUID;
