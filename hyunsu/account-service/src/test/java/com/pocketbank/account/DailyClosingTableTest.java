package com.pocketbank.account;

import static com.pocketbank.DbConstraintAssertions.assertViolates;
import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.TestcontainersConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@JdbcTest(properties = TestcontainersConfiguration.CONNECT_AS_OWNER)
@Import(TestcontainersConfiguration.class)
class DailyClosingTableTest {

    @Autowired
    JdbcClient jdbcClient;

    long accountId;

    @BeforeEach
    void 마감_하루_준비() {
        accountId = jdbcClient
                .sql(
                        "INSERT INTO accounts (account_number, owner_id, owner_name, status, opened_at)"
                                + " VALUES ('T-0000000301', '00000000-0000-0000-0000-00000000c0de', '홍길동', 'ACTIVE', now()) RETURNING id")
                .query(Long.class)
                .single();
        jdbcClient
                .sql("INSERT INTO daily_closings (business_date, closed_at) VALUES (DATE '2000-01-03', now())")
                .update();
    }

    @Test
    void 마감_기록과_일계와_계좌_잔액을_넣을_수_있다() {
        // 고객예금은 대변이 정상: 100 + 50 − 30. 현금은 차변이 정상: 100 + 50 − 30
        insertLedgerBalance("CUSTOMER_DEPOSIT", "100", "30", "50", "120");
        insertLedgerBalance("CASH", "100", "50", "30", "120");
        insertAccountBalance(accountId, "120");

        assertThat(jdbcClient
                        .sql("SELECT COUNT(*) FROM daily_ledger_balances WHERE business_date = DATE '2000-01-03'")
                        .query(Long.class)
                        .single())
                .isEqualTo(2L);
    }

    @Test
    void 일계의_차변_대변_합계는_음수일_수_없다() {
        assertViolates(
                "ck_daily_ledger_balances_totals_non_negative",
                () -> insertLedgerBalance("CASH", "100", "-10", "-10", "100"));
    }

    @Test
    void 계좌_마감_잔액은_음수일_수_없다() {
        assertViolates("ck_daily_account_balances_closing_non_negative", () -> insertAccountBalance(accountId, "-1"));
    }

    @Test
    void 마감_기록이_없는_날의_일계는_넣을_수_없다() {
        assertViolates("fk_daily_ledger_balances_closing", () -> jdbcClient
                .sql("INSERT INTO daily_ledger_balances"
                        + " (business_date, ledger_account, opening_balance, debit_total, credit_total, closing_balance)"
                        + " VALUES (DATE '2000-01-04', 'CASH', 0, 0, 0, 0)")
                .update());
    }

    @Test
    void 마감_기록이_없는_날의_계좌_잔액은_넣을_수_없다() {
        assertViolates("fk_daily_account_balances_closing", () -> jdbcClient
                .sql("INSERT INTO daily_account_balances (business_date, account_id, closing_balance)"
                        + " VALUES (DATE '2000-01-04', :id, 0)")
                .param("id", accountId)
                .update());
    }

    @Test
    void 같은_날을_두_번_마감할_수_없다() {
        assertViolates("pk_daily_closings", () -> jdbcClient
                .sql("INSERT INTO daily_closings (business_date, closed_at) VALUES (DATE '2000-01-03', now())")
                .update());
    }

    @Test
    void 계정과목표에_없는_계정과목의_일계는_외래_키가_거부한다() {
        assertViolates(
                "fk_daily_ledger_balances_ledger_account", () -> insertLedgerBalance("NOPE", "0", "0", "0", "0"));
    }

    @Test
    void 앱_계정은_마감_기록을_읽고_넣기만_한다() {
        for (String table : new String[] {"daily_closings", "daily_ledger_balances", "daily_account_balances"}) {
            assertThat(privilege("has_table_privilege('pocketbank_app', '" + table + "', 'SELECT')"))
                    .as(table)
                    .isTrue();
            assertThat(privilege("has_table_privilege('pocketbank_app', '" + table + "', 'INSERT')"))
                    .as(table)
                    .isTrue();
            assertThat(privilege("has_any_column_privilege('pocketbank_app', '" + table + "', 'UPDATE')"))
                    .as(table)
                    .isFalse();
            assertThat(privilege("has_table_privilege('pocketbank_app', '" + table + "', 'DELETE, TRUNCATE')"))
                    .as(table)
                    .isFalse();
        }
    }

    private void insertLedgerBalance(
            String ledgerAccount, String opening, String debit, String credit, String closing) {
        jdbcClient
                .sql("INSERT INTO daily_ledger_balances"
                        + " (business_date, ledger_account, opening_balance, debit_total, credit_total, closing_balance)"
                        + " VALUES (DATE '2000-01-03', :ledgerAccount, CAST(:opening AS NUMERIC),"
                        + " CAST(:debit AS NUMERIC), CAST(:credit AS NUMERIC), CAST(:closing AS NUMERIC))")
                .param("ledgerAccount", ledgerAccount)
                .param("opening", opening)
                .param("debit", debit)
                .param("credit", credit)
                .param("closing", closing)
                .update();
    }

    private void insertAccountBalance(long id, String closing) {
        jdbcClient
                .sql("INSERT INTO daily_account_balances (business_date, account_id, closing_balance)"
                        + " VALUES (DATE '2000-01-03', :id, CAST(:closing AS NUMERIC))")
                .param("id", id)
                .param("closing", closing)
                .update();
    }

    private boolean privilege(String expression) {
        return jdbcClient.sql("SELECT " + expression).query(Boolean.class).single();
    }
}
