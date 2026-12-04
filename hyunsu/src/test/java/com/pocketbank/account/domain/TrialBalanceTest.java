package com.pocketbank.account.domain;

import static com.pocketbank.account.domain.AccountFixtures.deposit;
import static com.pocketbank.account.domain.AccountFixtures.open;
import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.domain.TrialBalance.Row;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

// 시산표는 DB 의 모든 전표를 본다. 다른 데이터는 차대 트리거를 거쳐 들어와 균형이 맞으므로 차액과 불균형 전표를 정확히 본다
// 차대가 틀린 전표는 트리거가 막아서, 소유자 세션에서 트리거를 끄고 커밋한다. 다른 테스트에 남지 않게 테스트마다 지운다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
class TrialBalanceTest {

    @Autowired
    AccountService accountService;

    @Autowired
    TrialBalance trialBalance;

    @Autowired
    EntityManager entityManager;

    final List<Long> injectedEntryIds = new ArrayList<>();

    @AfterEach
    void deleteInjectedEntries() {
        if (injectedEntryIds.isEmpty()) {
            return;
        }
        asOwnerBypassingTriggers(owner -> {
            owner.sql("DELETE FROM journal_lines WHERE journal_entry_id IN (:ids)")
                    .param("ids", injectedEntryIds)
                    .update();
            return owner.sql("DELETE FROM journal_entries WHERE id IN (:ids)")
                    .param("ids", injectedEntryIds)
                    .update();
        });
        assertThat(trialBalance.findUnbalancedEntryIds()).as("지운 뒤에도 남은 불균형 전표").isEmpty();
    }

    @Test
    void 정상_거래는_계정별로_차변_대변_정상_방향_잔액에_더해지고_전체가_맞는다() {
        String accountNumber = open(accountService);
        entityManager.flush();
        TrialBalance.Sheet before = trialBalance.compute();

        deposit(accountService, accountNumber, "1000");
        entityManager.flush();
        TrialBalance.Sheet after = trialBalance.compute();

        assertThat(diff(before, after, "CASH")).isEqualTo(new Row("CASH", bd(1000), bd(0), bd(1000)));
        assertThat(diff(before, after, "CUSTOMER_DEPOSIT"))
                .isEqualTo(new Row("CUSTOMER_DEPOSIT", bd(0), bd(1000), bd(1000)));
        assertThat(after.balanced()).isTrue();
        assertThat(trialBalance.findUnbalancedEntryIds()).isEmpty();
    }

    @Test
    void 트리거를_우회한_차대_불일치_전표가_있으면_전체가_맞지_않고_그_전표를_찾는다() {
        long entryId = injectEntry("DEBIT");

        TrialBalance.Sheet sheet = trialBalance.compute();

        assertThat(sheet.balanced()).isFalse();
        assertThat(sheet.totalDebit().subtract(sheet.totalCredit())).isEqualByComparingTo("100");
        assertThat(trialBalance.findUnbalancedEntryIds()).containsExactly(entryId);
    }

    @Test
    void 두_전표의_오류가_서로_상쇄되면_전체는_맞아도_전표별_검사가_둘_다_찾는다() {
        long debitOnly = injectEntry("DEBIT");
        long creditOnly = injectEntry("CREDIT");

        assertThat(trialBalance.compute().balanced()).isTrue();
        assertThat(trialBalance.findUnbalancedEntryIds()).containsExactly(debitOnly, creditOnly);
    }

    @Test
    void 줄이_없는_전표도_불균형으로_찾는다() {
        long entryId = injectEntryWithoutLines();

        assertThat(trialBalance.findUnbalancedEntryIds()).containsExactly(entryId);
    }

    // 현금 100원 한 줄짜리 전표(차대가 맞지 않는다)
    private long injectEntry(String side) {
        long entryId = injectEntryWithoutLines();
        asOwnerBypassingTriggers(
                owner -> owner.sql("INSERT INTO journal_lines (journal_entry_id, ledger_account, side, amount)"
                                + " VALUES (:entry, 'CASH', :side, 100)")
                        .param("entry", entryId)
                        .param("side", side)
                        .update());
        return entryId;
    }

    private long injectEntryWithoutLines() {
        long entryId = asOwnerBypassingTriggers(owner -> owner.sql(
                        "INSERT INTO journal_entries (entry_type, posted_at, accounting_date) VALUES ('DEPOSIT', now(), (SELECT business_date FROM business_day)) RETURNING id")
                .query(Long.class)
                .single());
        injectedEntryIds.add(entryId);
        return entryId;
    }

    private static <T> T asOwnerBypassingTriggers(Function<JdbcClient, T> work) {
        DataSource owner = TestcontainersConfiguration.ownerDataSource();
        JdbcClient jdbcClient = JdbcClient.create(owner);
        return new TransactionTemplate(new DataSourceTransactionManager(owner)).execute(status -> {
            jdbcClient.sql("SET LOCAL session_replication_role = replica").update();
            return work.apply(jdbcClient);
        });
    }

    private static Row diff(TrialBalance.Sheet before, TrialBalance.Sheet after, String ledgerAccount) {
        Row b = row(before, ledgerAccount);
        Row a = row(after, ledgerAccount);
        return new Row(
                ledgerAccount,
                a.debit().subtract(b.debit()),
                a.credit().subtract(b.credit()),
                a.balance().subtract(b.balance()));
    }

    private static Row row(TrialBalance.Sheet sheet, String ledgerAccount) {
        return sheet.rows().stream()
                .filter(r -> r.ledgerAccount().equals(ledgerAccount))
                .findFirst()
                .orElseThrow();
    }

    private static BigDecimal bd(long value) {
        return BigDecimal.valueOf(value);
    }
}
