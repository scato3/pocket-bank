-- 계좌 정지·해지(레슨 8). 적용된 V1 은 고치지 않는다(Flyway 체크섬이 바뀌어 기존 DB 에서 앱이 시작되지 않는다)
ALTER TABLE accounts DROP CONSTRAINT ck_accounts_status;

ALTER TABLE accounts
    ADD CONSTRAINT ck_accounts_status CHECK (status IN ('ACTIVE', 'SUSPENDED', 'CLOSED'));

-- 해지 계좌의 잔액은 0원이다. 앱 검사(AccountEntity.close)를 거치지 않는 수동 SQL·버그로 돈이 남은 해지 계좌가 생기지 않게 한다
ALTER TABLE accounts
    ADD CONSTRAINT ck_accounts_closed_zero_balance CHECK (status <> 'CLOSED' OR balance = 0);
