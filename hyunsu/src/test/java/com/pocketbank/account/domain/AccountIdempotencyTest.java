package com.pocketbank.account.domain;

import static com.pocketbank.TestAccounts.balanceOf;
import static com.pocketbank.TestAccounts.ledgerLineCount;
import static com.pocketbank.TestIdempotencyKeys.newKey;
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

// 같은 멱등키로 다시 온 요청(레슨 9): 처리하지 않고 첫 결과를 그대로 돌려준다. 한 트랜잭션 안에서 본다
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
        String account = accountService.open("홍길동").accountNumber();
        IdempotencyKey key = newKey();

        TransactionResult first = accountService.deposit(key, account, new BigDecimal("1000"));
        TransactionResult retry = accountService.deposit(key, account, new BigDecimal("1000"));

        // 다시 보낸 요청은 첫 거래의 번호를 그대로 받는다. 새 번호면 클라이언트는 거래가 두 번 된 줄 안다
        assertThat(retry).isEqualTo(first);
        assertThat(retry.transactionId()).isNotNull().isEqualTo(lastTransactionOf(account));
        assertThat(balance(account)).isEqualTo("1000");
        assertThat(ledgerLineCount(jdbcClient, account)).isEqualTo(1L);
    }

    @Test
    void 같은_키로_출금을_다시_보내면_한_번만_출금된다() {
        String account = openWith("10000");
        IdempotencyKey key = newKey();

        accountService.withdraw(key, account, new BigDecimal("3000"));
        TransactionResult retry = accountService.withdraw(key, account, new BigDecimal("3000"));

        assertThat(retry.account().balance()).isEqualByComparingTo("7000");
        assertThat(balance(account)).isEqualTo("7000");
    }

    @Test
    void 같은_키로_이체를_다시_보내면_한_번만_이체된다() {
        String sender = openWith("10000");
        String receiver = accountService.open("김철수").accountNumber();
        IdempotencyKey key = newKey();

        accountService.transfer(key, sender, receiver, new BigDecimal("2000"));
        accountService.transfer(key, sender, receiver, new BigDecimal("2000"));

        assertThat(balance(sender)).isEqualTo("8000");
        assertThat(balance(receiver)).isEqualTo("2000");
    }

    @Test
    void 같은_키로_취소를_다시_보내면_422가_아니라_첫_결과를_받는다() {
        // 레슨 8a 에서 남긴 문제: 응답을 못 받고 다시 보낸 클라이언트가 TRANSACTION_ALREADY_CANCELED 를 받아 실패로 오해했다
        String account = openWith("1000");
        UUID deposit = lastTransactionOf(account);
        IdempotencyKey key = newKey();

        TransactionResult first = accountService.cancel(key, account, deposit);
        TransactionResult retry = accountService.cancel(key, account, deposit);

        assertThat(retry).isEqualTo(first);
        assertThat(retry.originalTransactionId()).isEqualTo(deposit);
        assertThat(balance(account)).isEqualTo("0");
    }

    @Test
    void 같은_키에_금액이_다르면_IDEMPOTENCY_KEY_REUSED이고_처리하지_않는다() {
        String account = accountService.open("홍길동").accountNumber();
        IdempotencyKey key = newKey();
        accountService.deposit(key, account, new BigDecimal("1000"));

        assertRejected(
                () -> accountService.deposit(key, account, new BigDecimal("2000")), ErrorCode.IDEMPOTENCY_KEY_REUSED);
        assertThat(balance(account)).isEqualTo("1000");
    }

    @Test
    void 같은_키에_계좌가_다르면_IDEMPOTENCY_KEY_REUSED() {
        // 키의 범위는 작업이다. 계좌번호는 요청 내용이라, 같은 키로 다른 계좌에 보내면 내용이 다르다
        String mine = accountService.open("홍길동").accountNumber();
        String other = accountService.open("김철수").accountNumber();
        IdempotencyKey key = newKey();
        accountService.deposit(key, mine, new BigDecimal("1000"));

        assertRejected(
                () -> accountService.deposit(key, other, new BigDecimal("1000")), ErrorCode.IDEMPOTENCY_KEY_REUSED);
    }

    @Test
    void 금액_표기만_다르면_같은_요청이다() {
        // 1000 과 1000.00 은 같은 금액이다. 요청 해시가 다르면 정상 재시도를 다른 요청으로 보고 거부한다
        String account = accountService.open("홍길동").accountNumber();
        IdempotencyKey key = newKey();

        accountService.deposit(key, account, new BigDecimal("1000"));
        accountService.deposit(key, account, new BigDecimal("1000.00"));

        assertThat(balance(account)).isEqualTo("1000");
    }

    // 지수가 큰 금액도 요청 해시를 만드는 데서 멈추지 않고 금액 검증까지 가서 INVALID_AMOUNT 가 된다
    // 해시는 금액 검증보다 먼저 만든다. 지수를 풀어 쓰면(toPlainString) 1E+100000000 은 1억 자 문자열이 된다
    @ParameterizedTest
    @ValueSource(strings = {"1E+100000000", "1E+2147483647"})
    @Timeout(5)
    void 지수가_큰_금액도_바로_INVALID_AMOUNT(String amount) {
        String account = accountService.open("홍길동").accountNumber();

        assertRejected(
                () -> accountService.deposit(newKey(), account, new BigDecimal(amount)), ErrorCode.INVALID_AMOUNT);
    }

    @Test
    void 작업이_다르면_같은_키도_따로_처리된다() {
        String account = accountService.open("홍길동").accountNumber();
        IdempotencyKey key = newKey();

        accountService.deposit(key, account, new BigDecimal("1000"));
        accountService.withdraw(key, account, new BigDecimal("1000"));

        assertThat(balance(account)).isEqualTo("0");
    }

    private String openWith(String amount) {
        String account = accountService.open("홍길동").accountNumber();
        accountService.deposit(newKey(), account, new BigDecimal(amount));
        return account;
    }

    private String balance(String account) {
        entityManager.flush();
        return balanceOf(jdbcClient, account);
    }

    private UUID lastTransactionOf(String account) {
        entityManager.flush();
        return jdbcClient
                .sql("SELECT public_id FROM journal_entries WHERE id = (SELECT MAX(journal_entry_id) FROM journal_lines"
                        + " WHERE account_id = (SELECT id FROM accounts WHERE account_number = :no))")
                .param("no", account)
                .query(UUID.class)
                .single();
    }
}
