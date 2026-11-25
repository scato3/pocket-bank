-- 계정과목표. 분개 줄의 계정과목을 V3 의 문자열 CHECK 대신 이 테이블의 외래 키로 막는다
-- 계정을 추가할 때 CHECK 를 지우고 다시 만드는 대신 행 하나를 넣으면 되고, 계정마다 종류·정상 잔액 방향을 함께 둔다
CREATE TABLE ledger_accounts (
    code VARCHAR(30) PRIMARY KEY,
    name VARCHAR(50) NOT NULL,
    account_type VARCHAR(20) NOT NULL,
    -- 잔액이 늘어나는 쪽. 계정 잔액은 정상 방향 합계 − 반대 방향 합계로 계산한다(고객예금이면 대변 − 차변)
    -- 종류에서 계산하지 않고 따로 둔다. 대손충당금처럼 자산인데 대변이 정상인 차감 계정이 있다
    normal_side VARCHAR(6) NOT NULL,
    CONSTRAINT ck_ledger_accounts_account_type
        CHECK (account_type IN ('ASSET', 'LIABILITY', 'EQUITY', 'REVENUE', 'EXPENSE')),
    CONSTRAINT ck_ledger_accounts_normal_side CHECK (normal_side IN ('DEBIT', 'CREDIT'))
);

INSERT INTO ledger_accounts (code, name, account_type, normal_side) VALUES
    ('CASH', '현금', 'ASSET', 'DEBIT'),
    ('CUSTOMER_DEPOSIT', '고객예금', 'LIABILITY', 'CREDIT');

ALTER TABLE journal_lines DROP CONSTRAINT ck_journal_lines_ledger_account;

ALTER TABLE journal_lines
    ADD CONSTRAINT fk_journal_lines_ledger_account FOREIGN KEY (ledger_account) REFERENCES ledger_accounts (code);

-- 외래 키에는 인덱스가 자동으로 생기지 않는다. 계정별 합계(대사)와 계정과목 삭제 시 참조 확인에 쓴다
CREATE INDEX ix_journal_lines_ledger_account ON journal_lines (ledger_account);
