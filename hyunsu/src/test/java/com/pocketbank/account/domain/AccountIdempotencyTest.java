package com.pocketbank.account.domain;

import static com.pocketbank.TestAccounts.balanceOf;
import static com.pocketbank.TestAccounts.lastTransactionOf;
import static com.pocketbank.TestAccounts.ledgerLineCount;
import static com.pocketbank.TestIdempotencyKeys.newKey;
import static com.pocketbank.account.domain.AccountFixtures.open;
import static com.pocketbank.account.domain.AccountFixtures.openWith;
import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.account.IdempotencyKey;
import com.pocketbank.account.TransactionResult;
import com.pocketbank.shared.ErrorCode;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

// 같은 멱등키로 다시 온 요청은 처리하지 않고 첫 결과를 그대로 돌려준다(한 트랜잭션 안에서 본다)
// 동시 요청과 업무 오류 뒤 재시도는 실제 커밋이 필요해 AccountConcurrencyTest 에 있다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
class AccountIdempotencyTest {

    @Autowired
    AccountService accountService;

    @Autowired
    EntityManager entityManager;

    @Autowired
    JdbcClient jdbcClient;

    @Test
    void 같은_키로_입금을_다시_보내면_한_번만_입금되고_같은_결과를_받는다() {
        String account = open(accountService);
        IdempotencyKey key = newKey();

        TransactionResult first = accountService.deposit(key, account, new BigDecimal("1000"));
        TransactionResult retry = accountService.deposit(key, account, new BigDecimal("1000"));

        entityManager.flush();
        assertThat(retry).isEqualTo(first);
        assertThat(retry.transactionId()).isNotNull().isEqualTo(lastTransactionOf(jdbcClient, account));
        assertThat(balance(account)).isEqualTo("1000");
        assertThat(ledgerLineCount(jdbcClient, account)).isEqualTo(1L);
    }

    @Test
    void 같은_키로_출금을_다시_보내면_한_번만_출금된다() {
        String account = openWith(accountService, "10000");
        IdempotencyKey key = newKey();

        accountService.withdraw(key, account, new BigDecimal("3000"));
        TransactionResult retry = accountService.withdraw(key, account, new BigDecimal("3000"));

        assertThat(retry.account().balance()).isEqualByComparingTo("7000");
        assertThat(balance(account)).isEqualTo("7000");
    }

    @Test
    void 같은_키로_이체를_다시_보내면_한_번만_이체된다() {
        String sender = openWith(accountService, "10000");
        String receiver = open(accountService, "김철수");
        IdempotencyKey key = newKey();

        accountService.transfer(key, sender, receiver, new BigDecimal("2000"));
        accountService.transfer(key, sender, receiver, new BigDecimal("2000"));

        assertThat(balance(sender)).isEqualTo("8000");
        assertThat(balance(receiver)).isEqualTo("2000");
    }

    @Test
    void 같은_키로_취소를_다시_보내면_422가_아니라_첫_결과를_받는다() {
        String account = openWith(accountService, "1000");
        entityManager.flush();
        UUID deposit = lastTransactionOf(jdbcClient, account);
        IdempotencyKey key = newKey();

        TransactionResult first = accountService.cancel(key, account, deposit);
        TransactionResult retry = accountService.cancel(key, account, deposit);

        assertThat(retry).isEqualTo(first);
        assertThat(retry.originalTransactionId()).isEqualTo(deposit);
        assertThat(balance(account)).isEqualTo("0");
    }

    @Test
    void 같은_키에_금액이_다르면_IDEMPOTENCY_KEY_REUSED이고_처리하지_않는다() {
        String account = open(accountService);
        IdempotencyKey key = newKey();
        accountService.deposit(key, account, new BigDecimal("1000"));

        assertRejected(
                () -> accountService.deposit(key, account, new BigDecimal("2000")), ErrorCode.IDEMPOTENCY_KEY_REUSED);
        assertThat(balance(account)).isEqualTo("1000");
    }

    @Test
    void 같은_키에_계좌가_다르면_IDEMPOTENCY_KEY_REUSED() {
        String mine = open(accountService);
        String other = open(accountService, "김철수");
        IdempotencyKey key = newKey();
        accountService.deposit(key, mine, new BigDecimal("1000"));

        assertRejected(
                () -> accountService.deposit(key, other, new BigDecimal("1000")), ErrorCode.IDEMPOTENCY_KEY_REUSED);
    }

    @Test
    void 금액_표기만_다르면_같은_요청이다() {
        String account = open(accountService);
        IdempotencyKey key = newKey();

        accountService.deposit(key, account, new BigDecimal("1000"));
        accountService.deposit(key, account, new BigDecimal("1000.00"));

        assertThat(balance(account)).isEqualTo("1000");
    }

    // 해시는 금액 검증보다 먼저 만든다. 지수를 풀어 쓰면(toPlainString) 1E+100000000 은 1억 자 문자열이 된다
    @ParameterizedTest
    @ValueSource(strings = {"1E+100000000", "1E+2147483647"})
    @Timeout(5)
    void 지수가_큰_금액도_바로_INVALID_AMOUNT(String amount) {
        String account = open(accountService);

        assertRejected(
                () -> accountService.deposit(newKey(), account, new BigDecimal(amount)), ErrorCode.INVALID_AMOUNT);
    }

    @Test
    void 작업이_다르면_같은_키도_따로_처리된다() {
        String account = open(accountService);
        IdempotencyKey key = newKey();

        accountService.deposit(key, account, new BigDecimal("1000"));
        accountService.withdraw(key, account, new BigDecimal("1000"));

        assertThat(balance(account)).isEqualTo("0");
    }

    private String balance(String account) {
        entityManager.flush();
        return balanceOf(jdbcClient, account);
    }
}
