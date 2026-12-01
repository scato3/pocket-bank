package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
import com.pocketbank.account.domain.JournalLineEntity.Side;
import jakarta.persistence.EntityManager;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@DataJpaTest
@Import(AccountDomainTestConfig.class)
class JournalEntryRepositoryTest {

    private static final Instant NOW = Instant.parse("2026-11-25T01:02:03.123456789Z");

    @Autowired
    JournalEntryRepository journalEntryRepository;

    @Autowired
    EntityManager entityManager;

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
        assertThat(lines(found))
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
        assertThat(lines(found))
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
        assertThat(lines(found))
                .containsExactly(
                        tuple(LedgerAccount.CUSTOMER_DEPOSIT, Side.DEBIT, accountId, "300"),
                        tuple(LedgerAccount.CUSTOMER_DEPOSIT, Side.CREDIT, toAccountId, "300"));
    }

    @ParameterizedTest
    @EnumSource(JournalEntryEntity.EntryType.class)
    void 코드의_전표_종류는_모두_DB가_허용한다(JournalEntryEntity.EntryType type) {
        // enum 에 값을 넣고 ck_journal_entries_entry_type 마이그레이션을 빠뜨리면 여기서 잡힌다
        // 줄 없는 전표라 커밋하면 V4 트리거가 거부하지만, 이 테스트는 롤백해 트리거가 돌지 않는다
        // 역분개는 원전표를 가리켜야 해서(V10) 원전표를 하나 만들어 가리킨다
        Long reversalOf = type == JournalEntryEntity.EntryType.REVERSAL ? insertDepositEntry() : null;
        int inserted = entityManager
                .createNativeQuery("INSERT INTO journal_entries (entry_type, posted_at, reversal_of)"
                        + " VALUES (:type, now(), :reversalOf)")
                .setParameter("type", type.name())
                .setParameter("reversalOf", reversalOf)
                .executeUpdate();

        assertThat(inserted).isEqualTo(1);
    }

    @ParameterizedTest
    @EnumSource(JournalEntryEntity.Status.class)
    void 코드의_전표_상태는_모두_DB가_허용한다(JournalEntryEntity.Status status) {
        int inserted = entityManager
                .createNativeQuery("INSERT INTO journal_entries (entry_type, posted_at, status)"
                        + " VALUES ('DEPOSIT', now(), :status)")
                .setParameter("status", status.name())
                .executeUpdate();

        assertThat(inserted).isEqualTo(1);
    }

    private long insertDepositEntry() {
        return ((Number) entityManager
                        .createNativeQuery("INSERT INTO journal_entries (entry_type, posted_at)"
                                + " VALUES ('DEPOSIT', now()) RETURNING id")
                        .getSingleResult())
                .longValue();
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
        // findForUpdateByPublicId 는 취소할 원전표를 거래번호로 잠그는 조회다(레슨 8a ④·⑤)
        assertThat(Arrays.stream(JournalEntryRepository.class.getMethods()).map(Method::getName))
                .containsExactlyInAnyOrder("save", "findById", "findForUpdateByPublicId");
    }

    @Test
    void 거래번호는_저장하고_다시_읽어도_같고_SQL로_넣은_전표도_받는다() {
        JournalEntryEntity saved =
                journalEntryRepository.save(JournalEntryEntity.deposit(accountId, new BigDecimal("1000"), NOW));
        entityManager.flush();
        entityManager.clear();

        assertThat(journalEntryRepository.findById(saved.getId()).orElseThrow().getPublicId())
                .isEqualTo(saved.getPublicId());
        // 운영 수작업·테스트처럼 SQL 로 바로 넣는 전표도 번호가 비지 않는다(DB 기본값)
        long sqlEntryId = insertDepositEntry();
        assertThat(jdbcClient
                        .sql("SELECT public_id IS NOT NULL FROM journal_entries WHERE id = :id")
                        .param("id", sqlEntryId)
                        .query(Boolean.class)
                        .single())
                .isTrue();
    }

    @Test
    void 원전표_취소_상태와_역분개_전표를_앱_계정_권한으로_저장한다() {
        // 앱 계정은 전표의 status 컬럼만 UPDATE 할 수 있다(V11). Hibernate UPDATE 에 다른 컬럼이 섞이면 flush 가 권한에서 실패한다
        JournalEntryEntity original =
                journalEntryRepository.save(JournalEntryEntity.deposit(accountId, new BigDecimal("1000"), NOW));
        entityManager.flush();

        JournalEntryEntity reversal = journalEntryRepository.save(original.reverse(NOW.plusSeconds(60)));
        entityManager.flush();
        entityManager.clear();

        JournalEntryEntity reversedOriginal =
                journalEntryRepository.findById(original.getId()).orElseThrow();
        assertThat(reversedOriginal.getStatus()).isEqualTo(JournalEntryEntity.Status.REVERSED);
        assertThat(reversedOriginal.getPublicId()).isEqualTo(original.getPublicId());
        JournalEntryEntity found =
                journalEntryRepository.findById(reversal.getId()).orElseThrow();
        assertThat(found.getEntryType()).isEqualTo(JournalEntryEntity.EntryType.REVERSAL);
        assertThat(found.getReversalOf()).isEqualTo(original.getId());
        assertThat(lines(found))
                .containsExactly(
                        tuple(LedgerAccount.CASH, Side.CREDIT, null, "1000"),
                        tuple(LedgerAccount.CUSTOMER_DEPOSIT, Side.DEBIT, accountId, "1000"));
    }

    // 줄 하나를 (계정과목, 차대, 계좌 id, 금액) 으로 펼친다. 금액은 문자열로 scale 까지 본다
    private static List<Tuple> lines(JournalEntryEntity entry) {
        return entry.getLines().stream()
                .map(line -> tuple(
                        line.getLedgerAccount(),
                        line.getSide(),
                        line.getAccountId(),
                        line.getAmount().toPlainString()))
                .toList();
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
