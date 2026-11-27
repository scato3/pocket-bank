package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;

import com.pocketbank.CommittedAccounts;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
import com.pocketbank.account.domain.JournalLineEntity.Side;
import jakarta.persistence.EntityManager;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(TestcontainersConfiguration.class)
class JournalEntryRepositoryTest {

    private static final Instant NOW = Instant.parse("2026-11-25T01:02:03.123456789Z");

    @Autowired
    JournalEntryRepository journalEntryRepository;

    @Autowired
    EntityManager entityManager;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    JdbcClient jdbcClient;

    long accountId;

    @BeforeEach
    void 계좌_준비() {
        // AccountEntity 는 id 를 내보내지 않아 SQL 로 만든다
        accountId = ((Number) entityManager
                        .createNativeQuery("INSERT INTO accounts (account_number, owner_name, status, opened_at)"
                                + " VALUES ('T-0000000201', '홍길동', 'ACTIVE', now()) RETURNING id")
                        .getSingleResult())
                .longValue();
    }

    @Test
    void 입금_전표를_저장하면_두_줄도_함께_저장된다() {
        JournalEntryEntity saved =
                journalEntryRepository.save(JournalEntryEntity.deposit(accountId, new BigDecimal("1000"), NOW));
        entityManager.flush();
        entityManager.clear();

        JournalEntryEntity found =
                journalEntryRepository.findById(saved.getId()).orElseThrow();

        assertThat(found.getEntryType()).isEqualTo(JournalEntryEntity.EntryType.DEPOSIT);
        assertThat(found.getPostedAt()).isEqualTo(Instant.parse("2026-11-25T01:02:03.123456Z"));
        assertThat(found.getLines())
                .extracting(
                        JournalLineEntity::getLedgerAccount,
                        JournalLineEntity::getSide,
                        JournalLineEntity::getAccountId,
                        line -> line.getAmount().toPlainString())
                .containsExactly(
                        tuple(LedgerAccount.CASH, Side.DEBIT, null, "1000"),
                        tuple(LedgerAccount.CUSTOMER_DEPOSIT, Side.CREDIT, accountId, "1000"));
    }

    @Test
    void 출금_전표도_저장하고_다시_읽을_수_있다() {
        JournalEntryEntity saved =
                journalEntryRepository.save(JournalEntryEntity.withdrawal(accountId, new BigDecimal("300"), NOW));
        entityManager.flush();
        entityManager.clear();

        JournalEntryEntity found =
                journalEntryRepository.findById(saved.getId()).orElseThrow();

        assertThat(found.getEntryType()).isEqualTo(JournalEntryEntity.EntryType.WITHDRAWAL);
        assertThat(found.getLines())
                .extracting(
                        JournalLineEntity::getLedgerAccount,
                        JournalLineEntity::getSide,
                        JournalLineEntity::getAccountId,
                        line -> line.getAmount().toPlainString())
                .containsExactly(
                        tuple(LedgerAccount.CUSTOMER_DEPOSIT, Side.DEBIT, accountId, "300"),
                        tuple(LedgerAccount.CASH, Side.CREDIT, null, "300"));
    }

    @Test
    void 이체_전표도_저장하고_다시_읽을_수_있다() {
        long toAccountId = ((Number) entityManager
                        .createNativeQuery("INSERT INTO accounts (account_number, owner_name, status, opened_at)"
                                + " VALUES ('T-0000000203', '김철수', 'ACTIVE', now()) RETURNING id")
                        .getSingleResult())
                .longValue();
        JournalEntryEntity saved = journalEntryRepository.save(
                JournalEntryEntity.transfer(accountId, toAccountId, new BigDecimal("300"), NOW));
        entityManager.flush();
        entityManager.clear();

        JournalEntryEntity found =
                journalEntryRepository.findById(saved.getId()).orElseThrow();

        assertThat(found.getEntryType()).isEqualTo(JournalEntryEntity.EntryType.TRANSFER);
        assertThat(found.getLines())
                .extracting(
                        JournalLineEntity::getLedgerAccount,
                        JournalLineEntity::getSide,
                        JournalLineEntity::getAccountId,
                        line -> line.getAmount().toPlainString())
                .containsExactly(
                        tuple(LedgerAccount.CUSTOMER_DEPOSIT, Side.DEBIT, accountId, "300"),
                        tuple(LedgerAccount.CUSTOMER_DEPOSIT, Side.CREDIT, toAccountId, "300"));
    }

    @Test
    void 코드의_전표_종류는_모두_DB가_허용한다() {
        // enum 에 값을 넣고 ck_journal_entries_entry_type 마이그레이션을 빠뜨리면 여기서 잡힌다
        // 줄 없는 전표라 커밋하면 V4 트리거가 거부하지만, 이 테스트는 롤백해 트리거가 돌지 않는다
        for (JournalEntryEntity.EntryType type : JournalEntryEntity.EntryType.values()) {
            entityManager
                    .createNativeQuery("INSERT INTO journal_entries (entry_type, posted_at) VALUES (:type, now())")
                    .setParameter("type", type.name())
                    .executeUpdate();
        }
    }

    @Test
    void 다시_읽은_줄은_id_순서다() {
        // 디스크에 놓이는 순서가 id 와 반대가 되도록 큰 id 를 먼저 넣는다
        long entryId = ((Number) entityManager
                        .createNativeQuery("INSERT INTO journal_entries (entry_type, posted_at)"
                                + " VALUES ('DEPOSIT', now()) RETURNING id")
                        .getSingleResult())
                .longValue();
        insertLine(9_000_000_002L, entryId, "CUSTOMER_DEPOSIT", accountId, "CREDIT");
        insertLine(9_000_000_001L, entryId, "CASH", null, "DEBIT");
        entityManager.clear();

        JournalEntryEntity found = journalEntryRepository.findById(entryId).orElseThrow();

        assertThat(found.getLines())
                .extracting(JournalLineEntity::getLedgerAccount)
                .containsExactly(LedgerAccount.CASH, LedgerAccount.CUSTOMER_DEPOSIT);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void JPA_트랜잭션에서_DB_차대_검사에_걸리면_커밋할_때_예외가_난다() {
        // Java 검증을 거친 전표는 맞으므로, 저장 뒤 SQL 로 금액을 바꿔 DB 트리거만 걸리게 한다
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        String accountNumber = "T-0000000202";
        try {
            assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
                        long newAccountId = ((Number) entityManager
                                        .createNativeQuery(
                                                "INSERT INTO accounts (account_number, owner_name, status, opened_at)"
                                                        + " VALUES (:no, '홍길동', 'ACTIVE', now()) RETURNING id")
                                        .setParameter("no", accountNumber)
                                        .getSingleResult())
                                .longValue();
                        JournalEntryEntity saved = journalEntryRepository.save(
                                JournalEntryEntity.deposit(newAccountId, new BigDecimal("1000"), NOW));
                        entityManager.flush();
                        entityManager
                                .createNativeQuery("UPDATE journal_lines SET amount = 900"
                                        + " WHERE journal_entry_id = :id AND side = 'CREDIT'")
                                .setParameter("id", saved.getId())
                                .executeUpdate();
                    }))
                    // 위반은 flush 가 아니라 커밋 때 터진다. Spring 은 커밋 실패도 DataIntegrityViolationException 으로 바꾼다
                    // (확인: 메시지 "Unable to commit against JDBC Connection")
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .satisfies(
                            e -> assertThat(((SQLException) NestedExceptionUtils.getMostSpecificCause(e)).getSQLState())
                                    .isEqualTo("23514")); // check_violation. V4 가 내는 오류 코드

            // 계좌·전표·줄이 모두 롤백됐다
            assertThat(CommittedAccounts.count(jdbcClient, accountNumber)).isZero();
        } finally {
            // 트리거가 망가져 커밋이 성공하면 데이터가 남으므로 그때를 위해 지운다
            CommittedAccounts.delete(jdbcClient, transactionManager, accountNumber);
        }
    }

    @Test
    void 코드의_계정과목과_DB_계정과목표가_같다() {
        // 한쪽에만 추가하면 저장 때 외래 키 위반(코드에만) 또는 쓰이지 않는 계정(DB 에만)이 생긴다
        List<String> codes = entityManager
                .createNativeQuery("SELECT code FROM ledger_accounts", String.class)
                .getResultList();

        assertThat(codes)
                .containsExactlyInAnyOrderElementsOf(
                        Arrays.stream(LedgerAccount.values()).map(Enum::name).toList());
    }

    @Test
    void 원장_저장소는_저장과_조회만_연다() {
        // 금지 이름을 고르는 대신 허용 목록으로 본다. remove… 나 @Modifying 쿼리처럼 다른 이름으로 생긴 길도 잡는다
        assertThat(Arrays.stream(JournalEntryRepository.class.getMethods()).map(Method::getName))
                .containsExactlyInAnyOrder("save", "findById");
    }

    private void insertLine(long id, long entryId, String ledgerAccount, Long lineAccountId, String side) {
        entityManager
                .createNativeQuery(
                        "INSERT INTO journal_lines (id, journal_entry_id, ledger_account, account_id, side, amount)"
                                + " VALUES (:id, :entryId, :ledgerAccount, :accountId, :side, 1000)")
                .setParameter("id", id)
                .setParameter("entryId", entryId)
                .setParameter("ledgerAccount", ledgerAccount)
                .setParameter("accountId", lineAccountId)
                .setParameter("side", side)
                .executeUpdate();
    }
}
