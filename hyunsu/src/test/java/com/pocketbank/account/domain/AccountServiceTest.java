package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.AccountResult;
import com.pocketbank.account.AccountStatus;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
// @DataJpaTest 는 @Service 와 운영 ClockConfig 를 스캔하지 않아 직접 넣는다. Clock 빈은 FixedClockConfig 하나다
@Import({TestcontainersConfiguration.class, AccountService.class, AccountServiceTest.FixedClockConfig.class})
class AccountServiceTest {

    static final Instant FIXED_NOW = Instant.parse("2026-11-17T09:00:00Z");

    @TestConfiguration
    static class FixedClockConfig {
        @Bean
        Clock clock() {
            return Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        }
    }

    @Autowired
    AccountService accountService;

    @Autowired
    AccountRepository accountRepository;

    @Autowired
    EntityManager entityManager;

    // 기본은 실제 save 를 그대로 부른다. 원장 저장 실패를 만들 때만 doThrow 로 바꾼다(테스트마다 초기화된다)
    @MockitoSpyBean
    JournalEntryRepository journalEntryRepository;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 트랜잭션_밖에서_개설하면_DB에_커밋되어_다른_조회에서도_보인다() {
        // 다른 테스트는 @DataJpaTest 트랜잭션 안이라 서비스가 readOnly 여도 통과한다. 이 테스트만 실패한다
        //   (확인: readOnly = true 로 바꾸면 "cannot execute nextval() in a read-only transaction")
        // 한계: @Transactional 을 지워도 통과한다(확인함). save() 가 자기 트랜잭션으로 커밋해서다
        //   입금 + 원장 단계의 "중간 실패 시 전부 롤백" 테스트로 따로 잡는다
        String accountNumber = accountService.open("박영희").accountNumber();
        try {
            assertThat(accountRepository.findByAccountNumber(accountNumber)).isPresent();
        } finally {
            // 커밋된 데이터라 직접 지운다
            accountRepository.findByAccountNumber(accountNumber).ifPresent(accountRepository::delete);
        }
    }

    @Test
    void 계좌를_개설하면_발급한_계좌번호로_저장된다() {
        AccountResult opened = accountService.open(" 홍길동 ");

        entityManager.flush();
        entityManager.clear();

        assertThat(opened.accountNumber()).matches("100-\\d{10}");
        // toResult 에서 필드를 잘못 옮기면 여기서 실패
        assertThat(opened.ownerName()).isEqualTo("홍길동");
        assertThat(opened.balance()).isEqualByComparingTo("0");
        assertThat(opened.status()).isEqualTo(AccountStatus.ACTIVE);
        AccountEntity found =
                accountRepository.findByAccountNumber(opened.accountNumber()).orElseThrow();
        assertThat(found.getOwnerName()).isEqualTo("홍길동");
        assertThat(found.getBalance()).isEqualByComparingTo("0");
    }

    @Test
    void 개설_시각은_주입받은_Clock의_시각이다() {
        AccountResult opened = accountService.open("홍길동");

        // 서비스가 Instant.now() 를 직접 부르면 실패한다
        assertThat(opened.openedAt()).isEqualTo(FIXED_NOW);
    }

    @Test
    void 두_번_개설하면_서로_다른_계좌번호가_발급된다() {
        String first = accountService.open("김철수").accountNumber();
        String second = accountService.open("김철수").accountNumber();

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void 예금주_이름이_비어_있으면_개설되지_않는다() {
        assertThatThrownBy(() -> accountService.open("  ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 입금하면_잔액이_늘고_차변_현금_대변_고객예금_전표가_남는다() {
        String accountNumber = accountService.open("홍길동").accountNumber();

        AccountResult result = accountService.deposit(accountNumber, new BigDecimal("1000"));
        entityManager.flush();
        entityManager.clear();

        assertThat(result.balance()).isEqualByComparingTo("1000");
        long accountId = accountIdOf(accountNumber);
        assertThat(balanceOf(accountId)).isEqualTo("1000");
        assertThat(jdbcClient
                        .sql("SELECT l.ledger_account || ':' || l.side || ':' || l.amount FROM journal_lines l"
                                + " WHERE l.journal_entry_id IN (SELECT journal_entry_id FROM journal_lines"
                                + " WHERE account_id = :id) ORDER BY l.id")
                        .param("id", accountId)
                        .query(String.class)
                        .list())
                .containsExactly("CASH:DEBIT:1000", "CUSTOMER_DEPOSIT:CREDIT:1000");
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 트랜잭션_밖에서_입금하면_잔액과_원장이_함께_커밋된다() {
        // 테스트 트랜잭션 안에서는 서비스에 @Transactional 이 없어도 통과한다. 운영처럼 서비스가 트랜잭션을 열어야 하는지 본다
        String accountNumber = accountService.open("박영희").accountNumber();
        long accountId = accountIdOf(accountNumber);
        try {
            accountService.deposit(accountNumber, new BigDecimal("1000"));

            assertThat(balanceOf(accountId)).isEqualTo("1000");
            assertThat(journalLineCountOf(accountId)).isEqualTo(1L);
        } finally {
            deleteCommitted(accountId);
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 원장_저장이_실패하면_잔액도_그대로다() {
        // 한계: 이 테스트 혼자서는 @Transactional 을 지워도 통과한다(확인함). 트랜잭션이 없으면 잔액이 애초에 저장되지
        //   않아서다. 바로 위 커밋 테스트가 그 경우를 잡으므로 둘이 짝이다
        String accountNumber = accountService.open("박영희").accountNumber();
        long accountId = accountIdOf(accountNumber);
        doThrow(new IllegalStateException("원장 저장 실패"))
                .when(journalEntryRepository)
                .save(any());
        try {
            assertThatThrownBy(() -> accountService.deposit(accountNumber, new BigDecimal("1000")))
                    .isInstanceOf(IllegalStateException.class);

            assertThat(balanceOf(accountId)).isEqualTo("0");
            assertThat(journalLineCountOf(accountId)).isZero();
        } finally {
            deleteCommitted(accountId);
        }
    }

    @Test
    void 원장에는_정수로_맞춘_금액을_적는다() {
        String accountNumber = accountService.open("홍길동").accountNumber();

        accountService.deposit(accountNumber, new BigDecimal("1E+3"));

        // DB 는 1E+3 도 1000 으로 저장해 DB 값으로는 구분이 안 된다. 원장 엔티티에 넘긴 값을 직접 본다
        verify(journalEntryRepository).save(argThat(entry -> entry.getLines().stream()
                .allMatch(line -> line.getAmount().scale() == 0
                        && line.getAmount().toPlainString().equals("1000"))));
    }

    @Test
    void 거부된_금액이면_원장을_쓰지_않는다() {
        String accountNumber = accountService.open("홍길동").accountNumber();

        assertThatThrownBy(() -> accountService.deposit(accountNumber, new BigDecimal("100.5")))
                .isInstanceOf(IllegalArgumentException.class);

        verify(journalEntryRepository, never()).save(any());
    }

    @Test
    void 없는_계좌에는_입금할_수_없다() {
        assertThatThrownBy(() -> accountService.deposit("100-9999999999", new BigDecimal("1000")))
                .isInstanceOf(IllegalArgumentException.class);

        verify(journalEntryRepository, never()).save(any());
    }

    private long accountIdOf(String accountNumber) {
        return jdbcClient
                .sql("SELECT id FROM accounts WHERE account_number = :no")
                .param("no", accountNumber)
                .query(Long.class)
                .single();
    }

    private String balanceOf(long accountId) {
        return jdbcClient
                .sql("SELECT balance::text FROM accounts WHERE id = :id")
                .param("id", accountId)
                .query(String.class)
                .single();
    }

    private long journalLineCountOf(long accountId) {
        return jdbcClient
                .sql("SELECT COUNT(*) FROM journal_lines WHERE account_id = :id")
                .param("id", accountId)
                .query(Long.class)
                .single();
    }

    // 커밋된 데이터라 직접 지운다. 외래 키 때문에 줄 → 전표 → 계좌 순서여야 한다
    // 트랜잭션 안에서 지운다. application.yml 의 auto-commit: false 때문에 트랜잭션 밖의 JdbcClient DELETE 는
    // 커밋되지 않고 커넥션 반납 때 사라진다(확인: 줄 DELETE 가 2행을 지웠다고 나온 뒤 다음 테스트에서 줄이 그대로 있었다)
    private void deleteCommitted(long accountId) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            List<Long> entryIds = jdbcClient
                    .sql("SELECT DISTINCT journal_entry_id FROM journal_lines WHERE account_id = :id")
                    .param("id", accountId)
                    .query(Long.class)
                    .list();
            if (!entryIds.isEmpty()) {
                jdbcClient
                        .sql("DELETE FROM journal_lines WHERE journal_entry_id IN (:ids)")
                        .param("ids", entryIds)
                        .update();
                jdbcClient
                        .sql("DELETE FROM journal_entries WHERE id IN (:ids)")
                        .param("ids", entryIds)
                        .update();
            }
            jdbcClient
                    .sql("DELETE FROM accounts WHERE id = :id")
                    .param("id", accountId)
                    .update();
        });
    }
}
