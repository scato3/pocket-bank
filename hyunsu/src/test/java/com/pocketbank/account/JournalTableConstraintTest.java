package com.pocketbank.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.TestcontainersConfiguration;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

@JdbcTest(properties = TestcontainersConfiguration.CONNECT_AS_OWNER)
@Import(TestcontainersConfiguration.class)
class JournalTableConstraintTest {

    private static final String BALANCE_TRIGGERS = "ck_journal_entry_balanced_lines, ck_journal_entry_balanced_entries";

    @Autowired
    JdbcClient jdbcClient;

    long accountId;
    long entryId;

    @BeforeEach
    void 계좌와_전표_헤더_준비() {
        accountId = jdbcClient
                .sql("INSERT INTO accounts (account_number, owner_name, status, opened_at)"
                        + " VALUES ('T-0000000101', '홍길동', 'ACTIVE', now()) RETURNING id")
                .query(Long.class)
                .single();
        entryId = jdbcClient
                .sql("INSERT INTO journal_entries (entry_type, posted_at) VALUES ('DEPOSIT', now()) RETURNING id")
                .query(Long.class)
                .single();
    }

    @Test
    void 입금_전표의_차변_현금과_대변_고객예금_줄을_저장할_수_있다() {
        insertLine(entryId, "CASH", null, "DEBIT", "1000");
        insertLine(entryId, "CUSTOMER_DEPOSIT", accountId, "CREDIT", "1000");

        assertThat(jdbcClient
                        .sql("SELECT COUNT(*) FROM journal_lines WHERE journal_entry_id = :id")
                        .param("id", entryId)
                        .query(Long.class)
                        .single())
                .isEqualTo(2L);
    }

    // 테스트 하나에 거부되는 INSERT 는 하나만 둔다. PostgreSQL 은 오류가 난 트랜잭션의 이후 SQL 을 모두 거부해서
    // 두 번째 단언이 엉뚱한 오류(current transaction is aborted)로 실패한다
    @ParameterizedTest
    @ValueSource(strings = {"0", "-1000"})
    void 금액이_0_이하인_분개_줄은_DB가_거부한다(String amount) {
        assertThatThrownBy(() -> insertLine(entryId, "CASH", null, "DEBIT", amount))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_journal_lines_amount_positive");
    }

    @Test
    void 고객예금_줄에_계좌가_없으면_DB가_거부한다() {
        // 계좌 없는 고객예금 줄은 어느 고객 돈인지 몰라 계좌별 대사(11번)를 할 수 없다
        assertThatThrownBy(() -> insertLine(entryId, "CUSTOMER_DEPOSIT", null, "CREDIT", "1000"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_journal_lines_customer_deposit_account");
    }

    @Test
    void 현금_줄에_계좌가_있으면_DB가_거부한다() {
        // 현금 줄이 계좌를 가리키면 계좌별 거래 내역·대사에 고객 돈이 아닌 줄이 섞인다
        assertThatThrownBy(() -> insertLine(entryId, "CASH", accountId, "DEBIT", "1000"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_journal_lines_customer_deposit_account");
    }

    @Test
    void 계정과목표에_없는_계정과목은_DB가_거부한다() {
        assertThatThrownBy(() -> insertLine(entryId, "CASHH", null, "DEBIT", "1000"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("fk_journal_lines_ledger_account");
    }

    @Test
    void 계정과목표에는_입금에_쓰는_두_계정이_종류와_정상_잔액_방향과_함께_있다() {
        assertThat(jdbcClient
                        .sql(
                                "SELECT code || ':' || account_type || ':' || normal_side FROM ledger_accounts ORDER BY code")
                        .query(String.class)
                        .list())
                .containsExactly("CASH:ASSET:DEBIT", "CUSTOMER_DEPOSIT:LIABILITY:CREDIT");
    }

    @Test
    void 정의되지_않은_계정_종류는_DB가_거부한다() {
        assertThatThrownBy(() -> insertLedgerAccount("TEST_ACCOUNT", "ASSETS", "DEBIT"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_ledger_accounts_account_type");
    }

    @Test
    void 정의되지_않은_정상_잔액_방향은_DB가_거부한다() {
        assertThatThrownBy(() -> insertLedgerAccount("TEST_ACCOUNT", "ASSET", "DEBET"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_ledger_accounts_normal_side");
    }

    @Test
    void 자산이지만_대변이_정상인_차감_계정도_만들_수_있다() {
        // 대손충당금처럼 자산을 깎는 계정은 대변이 정상이다. 종류로 방향을 강제하면 이런 계정을 못 만든다
        insertLedgerAccount("TEST_ALLOWANCE", "ASSET", "CREDIT");

        assertThat(jdbcClient
                        .sql("SELECT normal_side FROM ledger_accounts WHERE code = 'TEST_ALLOWANCE'")
                        .query(String.class)
                        .single())
                .isEqualTo("CREDIT");
    }

    @Test
    void 정의되지_않은_차대_구분은_DB가_거부한다() {
        assertThatThrownBy(() -> insertLine(entryId, "CASH", null, "DEBET", "1000"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_journal_lines_side");
    }

    @Test
    void 정의되지_않은_전표_종류는_DB가_거부한다() {
        assertThatThrownBy(() -> jdbcClient
                        .sql("INSERT INTO journal_entries (entry_type, posted_at) VALUES ('DEPOSITT', now())")
                        .update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_journal_entries_entry_type");
    }

    @Test
    void 없는_전표를_가리키는_줄은_DB가_거부한다() {
        assertThatThrownBy(() -> insertLine(-1L, "CASH", null, "DEBIT", "1000"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("fk_journal_lines_journal_entry");
    }

    @Test
    void 없는_계좌를_가리키는_줄은_DB가_거부한다() {
        assertThatThrownBy(() -> insertLine(entryId, "CUSTOMER_DEPOSIT", -1L, "CREDIT", "1000"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("fk_journal_lines_account");
    }

    // 차대 일치는 커밋 직전에 검사한다(지연 제약). 테스트 트랜잭션은 커밋하지 않고 롤백되므로 검사 시점을 지금으로 당겨 본다
    @Test
    void 차변과_대변_합계가_같은_전표는_차대_검사를_통과한다() {
        insertLine(entryId, "CASH", null, "DEBIT", "1000");
        insertLine(entryId, "CUSTOMER_DEPOSIT", accountId, "CREDIT", "1000");

        checkDeferredConstraintsNow();
    }

    @Test
    void 차변과_대변_합계가_다른_전표는_DB가_거부한다() {
        insertLine(entryId, "CASH", null, "DEBIT", "1000");
        insertLine(entryId, "CUSTOMER_DEPOSIT", accountId, "CREDIT", "900");

        assertThatThrownBy(this::checkDeferredConstraintsNow)
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_journal_entry_balanced");
    }

    @Test
    void 한쪽_줄만_있는_전표는_DB가_거부한다() {
        insertLine(entryId, "CASH", null, "DEBIT", "1000");

        assertThatThrownBy(this::checkDeferredConstraintsNow)
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_journal_entry_balanced");
    }

    @Test
    void 줄이_없는_전표_헤더는_DB가_거부한다() {
        // 줄이 없으면 차변·대변이 둘 다 0 이라 합계만 비교하면 통과한다
        assertThatThrownBy(this::checkDeferredConstraintsNow)
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_journal_entry_balanced");
    }

    // 원장은 추가만 한다(append-only). 잘못된 거래는 고치지 않고 역분개 전표를 새로 쓴다(레슨 8a)
    // 전에는 이 자리에서 "금액을 고치면 차대 검사에 걸린다", "줄과 전표를 함께 지우면 통과한다"를 확인했다. 이제 고치기·지우기 자체가 막힌다
    @Test
    void 원장_줄은_고칠_수_없다() {
        insertBalancedLines();

        assertAppendOnly(() -> jdbcClient
                .sql("UPDATE journal_lines SET amount = 900 WHERE journal_entry_id = :id AND side = 'CREDIT'")
                .param("id", entryId)
                .update());
    }

    @Test
    void 원장_줄은_지울_수_없다() {
        insertBalancedLines();

        assertAppendOnly(() -> jdbcClient
                .sql("DELETE FROM journal_lines WHERE journal_entry_id = :id")
                .param("id", entryId)
                .update());
    }

    @Test
    void 전표는_지울_수_없다() {
        insertBalancedLines();

        assertAppendOnly(() -> jdbcClient
                .sql("DELETE FROM journal_entries WHERE id = :id")
                .param("id", entryId)
                .update());
    }

    // PostgreSQL 은 트랜잭션 안에서 문장 하나가 실패하면 나머지를 거부해, 실패 확인은 테스트마다 하나씩 한다
    @ParameterizedTest
    @ValueSource(strings = {"posted_at = posted_at - INTERVAL '1 day'", "entry_type = 'WITHDRAWAL'"})
    void 전표의_종류와_시각은_고칠_수_없다(String change) {
        insertBalancedLines();

        assertAppendOnly(() -> jdbcClient
                .sql("UPDATE journal_entries SET " + change + " WHERE id = :id")
                .param("id", entryId)
                .update());
    }

    // journal_entries 를 비우는 경우는 JournalCommitTest 에 있다(@BeforeEach 가 넣은 전표의 지연 트리거가 남아 여기서는 다른 이유로 실패한다)
    @Test
    void 원장_줄은_통째로_비울_수_없다() {
        assertAppendOnly(() -> jdbcClient.sql("TRUNCATE journal_lines").update());
    }

    @Test
    void 전표는_정상에서_취소됨으로만_바꿀_수_있다() {
        insertBalancedLines();

        jdbcClient
                .sql("UPDATE journal_entries SET status = 'REVERSED' WHERE id = :id")
                .param("id", entryId)
                .update();

        assertThat(statusOf(entryId)).isEqualTo("REVERSED");
        assertAppendOnly(() -> jdbcClient
                .sql("UPDATE journal_entries SET status = 'POSTED' WHERE id = :id")
                .param("id", entryId)
                .update());
    }

    @Test
    void 취소됨으로_바꾸면서_다른_컬럼도_바꿀_수는_없다() {
        insertBalancedLines();

        assertAppendOnly(() -> jdbcClient
                .sql("UPDATE journal_entries SET status = 'REVERSED', posted_at = posted_at + INTERVAL '1 second'"
                        + " WHERE id = :id")
                .param("id", entryId)
                .update());
    }

    @Test
    void 이미_취소된_전표를_다시_바꿀_수_없다() {
        insertBalancedLines();
        jdbcClient
                .sql("UPDATE journal_entries SET status = 'REVERSED' WHERE id = :id")
                .param("id", entryId)
                .update();

        assertAppendOnly(() -> jdbcClient
                .sql("UPDATE journal_entries SET status = 'REVERSED' WHERE id = :id")
                .param("id", entryId)
                .update());
    }

    @Test
    void 새_전표는_정상_상태로_저장된다() {
        insertBalancedLines();

        assertThat(statusOf(entryId)).isEqualTo("POSTED");
    }

    @Test
    void 역분개_전표는_원전표를_가리켜야_한다() {
        assertThatThrownBy(() -> insertEntry("REVERSAL", null))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_journal_entries_reversal_of");
    }

    @Test
    void 역분개가_아닌_전표는_원전표를_가리킬_수_없다() {
        assertThatThrownBy(() -> insertEntry("DEPOSIT", entryId))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_journal_entries_reversal_of");
    }

    @Test
    void 원전표_하나에_역분개는_하나만_있다() {
        insertBalancedLines();
        insertEntry("REVERSAL", entryId);
        assertThatThrownBy(() -> insertEntry("REVERSAL", entryId))
                .isInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("uq_journal_entries_reversal_of");
    }

    @Test
    void 역분개_전표는_다시_취소할_수_없다() {
        insertBalancedLines();
        long reversalId = insertEntry("REVERSAL", entryId);

        assertThatThrownBy(() -> jdbcClient
                        .sql("UPDATE journal_entries SET status = 'REVERSED' WHERE id = :id")
                        .param("id", reversalId)
                        .update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_journal_entries_reversal_not_reversed");
    }

    private void insertBalancedLines() {
        insertLine(entryId, "CASH", null, "DEBIT", "1000");
        insertLine(entryId, "CUSTOMER_DEPOSIT", accountId, "CREDIT", "1000");
    }

    // 줄 없는 전표라 커밋하면 차대 검사에 걸리지만, 테스트 트랜잭션이 롤백돼 검사가 돌지 않는다
    private long insertEntry(String entryType, Long reversalOf) {
        return jdbcClient
                .sql("INSERT INTO journal_entries (entry_type, posted_at, reversal_of) VALUES (:type, now(), :of)"
                        + " RETURNING id")
                .param("type", entryType)
                .param("of", reversalOf)
                .query(Long.class)
                .single();
    }

    private String statusOf(long id) {
        return jdbcClient
                .sql("SELECT status FROM journal_entries WHERE id = :id")
                .param("id", id)
                .query(String.class)
                .single();
    }

    private static void assertAppendOnly(ThrowingCallable change) {
        assertThatThrownBy(change)
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("journal_append_only");
    }

    // IMMEDIATE 는 트랜잭션이 끝날 때까지 남아 이후 문장을 하나씩 검사한다. 검사 뒤 DEFERRED 로 돌려 운영과 같게 둔다
    // ALL 대신 이름을 쓴다. ALL DEFERRED 는 원래 즉시 검사하는 다른 지연 가능 제약까지 미룬다
    private void checkDeferredConstraintsNow() {
        jdbcClient.sql("SET CONSTRAINTS " + BALANCE_TRIGGERS + " IMMEDIATE").update();
        jdbcClient.sql("SET CONSTRAINTS " + BALANCE_TRIGGERS + " DEFERRED").update();
    }

    private void insertLedgerAccount(String code, String accountType, String normalSide) {
        jdbcClient
                .sql("INSERT INTO ledger_accounts (code, name, account_type, normal_side)"
                        + " VALUES (:code, '테스트', :accountType, :normalSide)")
                .param("code", code)
                .param("accountType", accountType)
                .param("normalSide", normalSide)
                .update();
    }

    private void insertLine(long journalEntryId, String ledgerAccount, Long accountId, String side, String amount) {
        jdbcClient
                .sql("INSERT INTO journal_lines (journal_entry_id, ledger_account, account_id, side, amount)"
                        + " VALUES (:entryId, :ledgerAccount, :accountId, :side, CAST(:amount AS NUMERIC))")
                .param("entryId", journalEntryId)
                .param("ledgerAccount", ledgerAccount)
                .param("accountId", accountId)
                .param("side", side)
                .param("amount", amount)
                .update();
    }
}
