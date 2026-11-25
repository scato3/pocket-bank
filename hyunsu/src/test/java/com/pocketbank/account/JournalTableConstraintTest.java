package com.pocketbank.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.TestcontainersConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(TestcontainersConfiguration.class)
class JournalTableConstraintTest {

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
    void 정의되지_않은_계정과목은_DB가_거부한다() {
        assertThatThrownBy(() -> insertLine(entryId, "CASHH", null, "DEBIT", "1000"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_journal_lines_ledger_account");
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
