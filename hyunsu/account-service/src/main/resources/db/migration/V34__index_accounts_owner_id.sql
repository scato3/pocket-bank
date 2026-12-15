-- 내 계좌 목록. CONCURRENTLY 라 만드는 동안 계좌 쓰기(잔액 변경)를 막지 않는다
CREATE INDEX CONCURRENTLY ix_accounts_owner_id ON accounts (owner_id);
