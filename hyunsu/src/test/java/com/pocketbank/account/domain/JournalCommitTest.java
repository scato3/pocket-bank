package com.pocketbank.account.domain;

import static com.pocketbank.DbConstraintAssertions.assertViolates;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.TestAccounts;
import com.pocketbank.TestcontainersConfiguration;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

// 원장 차대 검사(V4 지연 트리거)가 운영처럼 커밋할 때 실제로 걸리는지 본다. 테스트 트랜잭션 없이 직접 커밋한다
// 함정: 커밋 경로 테스트를 @BeforeEach 로 데이터를 넣는 클래스에 두지 않는다. 그 준비는 트랜잭션 밖에서 돌아
// auto-commit 이 꺼져 있어 우연히 버려질 뿐이다. 그래서 @BeforeEach 가 없다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class JournalCommitTest {

    private static final Instant NOW = Instant.parse("2026-11-25T01:02:03.123456789Z");

    @Autowired
    JournalEntryRepository journalEntryRepository;

    @Autowired
    EntityManager entityManager;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    PlatformTransactionManager transactionManager;

    // 커밋된 데이터라 테스트가 실패해도 @AfterEach 에서 원장과 함께 지운다(공유 컨테이너)
    final List<String> committedAccounts = new ArrayList<>();

    @AfterEach
    void 커밋된_계좌_지우기() {
        TestAccounts.deleteAll(committedAccounts);
    }

    @Test
    void 차대가_어긋난_전표는_커밋할_때_거부되고_아무것도_남지_않는다() {
        // 실패하면 전부 롤백되므로 지울 데이터가 없다
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        String marker = "2001-01-01T00:00:00Z";

        assertViolates(
                "ck_journal_entry_balanced",
                () -> transaction.executeWithoutResult(status -> {
                    long unbalancedEntryId = jdbcClient
                            .sql(
                                    "INSERT INTO journal_entries (entry_type, posted_at, accounting_date)"
                                            + " VALUES ('DEPOSIT', CAST(:at AS TIMESTAMPTZ), (SELECT business_date FROM business_day)) RETURNING id")
                            .param("at", marker)
                            .query(Long.class)
                            .single();
                    insertCashLine(unbalancedEntryId, "DEBIT", "1000");
                    insertCashLine(unbalancedEntryId, "CREDIT", "900");
                }));

        assertThat(jdbcClient
                        .sql("SELECT COUNT(*) FROM journal_entries WHERE posted_at = CAST(:at AS TIMESTAMPTZ)")
                        .param("at", marker)
                        .query(Long.class)
                        .single())
                .isZero();
    }

    @Test
    void JPA_트랜잭션에서_DB_차대_검사에_걸리면_커밋할_때_예외가_난다() {
        // Java 검증을 거친 전표는 맞으므로, 저장 뒤 SQL 로 줄을 하나 더 넣어 DB 차대 트리거만 걸리게 한다(원장은 고칠 수 없다)
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        String accountNumber = "T-0000000202";
        // 트리거가 망가져 커밋이 성공하면 데이터가 남으므로 그때를 위해 지운다
        committedAccounts.add(accountNumber);
        LocalDate businessDate = jdbcClient
                .sql("SELECT business_date FROM business_day")
                .query(LocalDate.class)
                .single();
        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
                    long newAccountId = ((Number) entityManager
                                    .createNativeQuery(
                                            "INSERT INTO accounts (account_number, owner_name, status, opened_at)"
                                                    + " VALUES (:no, '홍길동', 'ACTIVE', now()) RETURNING id")
                                    .setParameter("no", accountNumber)
                                    .getSingleResult())
                            .longValue();
                    JournalEntryEntity saved = journalEntryRepository.save(
                            JournalEntryEntity.deposit(newAccountId, new BigDecimal("1000"), NOW, businessDate));
                    entityManager.flush();
                    entityManager
                            .createNativeQuery(
                                    "INSERT INTO journal_lines (journal_entry_id, ledger_account, side, amount)"
                                            + " VALUES (:id, 'CASH', 'DEBIT', 100)")
                            .setParameter("id", saved.getId())
                            .executeUpdate();
                }))
                // 위반은 flush 가 아니라 커밋 때 터진다. Spring 은 커밋 실패도 DataIntegrityViolationException 으로 바꾼다
                .isInstanceOf(DataIntegrityViolationException.class)
                // 회계일 트리거(V20)도 같은 23514 라 트리거 이름까지 본다
                .satisfies(e -> assertThat(NestedExceptionUtils.getMostSpecificCause(e))
                        .isInstanceOfSatisfying(SQLException.class, sql -> assertThat(sql.getSQLState())
                                .isEqualTo("23514")) // check_violation. V4 가 내는 오류 코드
                        .hasMessageContaining("ck_journal_entry_balanced"));

        assertThat(TestAccounts.count(jdbcClient, accountNumber)).isZero();
    }

    @Test
    void 전표는_통째로_비울_수_없다() {
        // 줄이 외래 키로 가리켜 CASCADE 없이는 외래 키 때문에도 실패한다. 트리거가 막는지 보려고 CASCADE 를 붙인다
        // 트리거가 망가져 있으면 공유 컨테이너의 원장이 통째로 지워지므로, 결과와 상관없이 롤백한다
        // 소유자로 접속한다(이유: TestcontainersConfiguration.CONNECT_AS_OWNER)
        DataSource owner = TestcontainersConfiguration.ownerDataSource();
        TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(owner));

        assertViolates(
                "journal_append_only",
                () -> transaction.executeWithoutResult(status -> {
                    status.setRollbackOnly();
                    JdbcClient.create(owner)
                            .sql("TRUNCATE journal_entries CASCADE")
                            .update();
                }));
    }

    private void insertCashLine(long journalEntryId, String side, String amount) {
        jdbcClient
                .sql("INSERT INTO journal_lines (journal_entry_id, ledger_account, side, amount)"
                        + " VALUES (:entryId, 'CASH', :side, CAST(:amount AS NUMERIC))")
                .param("entryId", journalEntryId)
                .param("side", side)
                .param("amount", amount)
                .update();
    }
}
