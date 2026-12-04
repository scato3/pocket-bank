-- 일 마감. 영업일 하나에 한 행이고, 그날의 일계와 계좌 마감 잔액이 이 행을 가리킨다
CREATE TABLE daily_closings (
    business_date DATE        NOT NULL,
    closed_at     TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_daily_closings PRIMARY KEY (business_date)
);

-- 계정과목별 일계. 잔액은 정상 방향 기준이다(ledger_accounts.normal_side)
CREATE TABLE daily_ledger_balances (
    business_date   DATE           NOT NULL,
    ledger_account  VARCHAR(30)    NOT NULL,
    opening_balance NUMERIC(19, 0) NOT NULL,
    debit_total     NUMERIC(19, 0) NOT NULL,
    credit_total    NUMERIC(19, 0) NOT NULL,
    closing_balance NUMERIC(19, 0) NOT NULL,

    CONSTRAINT pk_daily_ledger_balances PRIMARY KEY (business_date, ledger_account),
    CONSTRAINT fk_daily_ledger_balances_closing FOREIGN KEY (business_date) REFERENCES daily_closings (business_date),
    CONSTRAINT fk_daily_ledger_balances_ledger_account FOREIGN KEY (ledger_account) REFERENCES ledger_accounts (code),
    CONSTRAINT ck_daily_ledger_balances_totals_non_negative CHECK (debit_total >= 0 AND credit_total >= 0)
);

-- 계좌별 마감 잔액. 그날 거래가 있던 계좌만 넣는다
CREATE TABLE daily_account_balances (
    business_date   DATE           NOT NULL,
    account_id      BIGINT         NOT NULL,
    closing_balance NUMERIC(19, 0) NOT NULL,

    CONSTRAINT pk_daily_account_balances PRIMARY KEY (business_date, account_id),
    CONSTRAINT fk_daily_account_balances_closing FOREIGN KEY (business_date) REFERENCES daily_closings (business_date),
    CONSTRAINT fk_daily_account_balances_account FOREIGN KEY (account_id) REFERENCES accounts (id),
    CONSTRAINT ck_daily_account_balances_closing_non_negative CHECK (closing_balance >= 0)
);

-- 거래가 뜸한 계좌의 전일 잔액은 며칠 전 행이라, 계좌의 마지막 마감 잔액을 찾는 데 쓴다
CREATE INDEX ix_daily_account_balances_account ON daily_account_balances (account_id, business_date);

-- 앱 계정은 넣기만 한다
GRANT SELECT, INSERT ON daily_closings, daily_ledger_balances, daily_account_balances TO pocketbank_app;
