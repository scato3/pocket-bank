-- 계좌 주인(채널계 users.id). 다른 DB 라 외래 키는 없다
-- NOT NULL 을 걸지 않는다. 이 열이 생기기 전 계좌는 주인을 알 수 없어 NULL 로 남고, 그 계좌는 주인 확인에서 늘 404 다(이체는 받는다)
-- 함정: CHECK (owner_id IS NOT NULL) NOT VALID 도 안 된다. NOT VALID 는 기존 행 검사만 건너뛰고, 그 행을 UPDATE(잔액·보류)하면 다시 검사해 실패한다
-- 새 계좌의 주인은 AccountEntity 가 지킨다. 앱 계정에 UPDATE 를 주지 않아 주인이 바뀌지 않고, 잠금 밖에서 한 주인 확인이 거래 끝까지 맞다
ALTER TABLE accounts ADD COLUMN owner_id UUID;
