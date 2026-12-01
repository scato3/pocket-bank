package com.pocketbank.account.domain;

import static com.pocketbank.TestIdempotencyKeys.newKey;
import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;

import com.pocketbank.account.TransactionPage;
import com.pocketbank.account.TransactionPage.Item;
import com.pocketbank.account.TransactionPage.Type;
import com.pocketbank.shared.ErrorCode;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;

@DataJpaTest
@Import(AccountDomainTestConfig.class)
class TransactionHistoryQueryTest {

    @Autowired
    AccountService accountService;

    @Autowired
    TransactionHistoryQuery transactionHistoryQuery;

    @Autowired
    JournalEntryRepository journalEntryRepository;

    @Autowired
    EntityManager entityManager;

    @Test
    void 최근_거래부터_종류와_금액을_돌려준다() {
        String mine = accountService.open("홍길동").accountNumber();
        String other = accountService.open("김철수").accountNumber();
        accountService.deposit(newKey(), mine, new BigDecimal("1000"));
        accountService.withdraw(newKey(), mine, new BigDecimal("100"));
        accountService.transfer(newKey(), mine, other, new BigDecimal("200"));
        accountService.transfer(newKey(), other, mine, new BigDecimal("50"));

        TransactionPage page = firstPage(mine, 10);

        assertThat(page.items())
                .extracting(Item::type, item -> item.amount().toPlainString())
                .containsExactly(
                        tuple(Type.TRANSFER_IN, "50"),
                        tuple(Type.TRANSFER_OUT, "200"),
                        tuple(Type.WITHDRAWAL, "100"),
                        tuple(Type.DEPOSIT, "1000"));
        assertThat(page.items()).allSatisfy(item -> assertThat(item.postedAt()).isNotNull());
        // 같은 이체 전표가 상대 계좌에는 반대 방향으로 보인다
        assertThat(firstPage(other, 10).items())
                .extracting(Item::type, item -> item.amount().toPlainString())
                .containsExactly(tuple(Type.TRANSFER_OUT, "50"), tuple(Type.TRANSFER_IN, "200"));
    }

    @Test
    void 취소된_거래는_그대로_보이고_취소_줄이_원거래_종류별로_따로_보인다() {
        // 사용자 결정: 원거래는 그대로 두고 취소 줄을 따로 보인다(은행 앱의 "입금취소"). 잔액은 이 테스트가 보지 않는다
        String mine = accountService.open("홍길동").accountNumber();
        String other = accountService.open("김철수").accountNumber();
        accountService.deposit(newKey(), mine, new BigDecimal("1000"));
        reverseLatestEntry();
        accountService.withdraw(newKey(), mine, new BigDecimal("100"));
        reverseLatestEntry();
        accountService.transfer(newKey(), mine, other, new BigDecimal("200"));
        reverseLatestEntry();
        accountService.transfer(newKey(), other, mine, new BigDecimal("50"));
        reverseLatestEntry();

        assertThat(firstPage(mine, 10).items())
                .extracting(Item::type, item -> item.amount().toPlainString())
                .containsExactly(
                        tuple(Type.TRANSFER_IN_CANCELED, "50"),
                        tuple(Type.TRANSFER_IN, "50"),
                        tuple(Type.TRANSFER_OUT_CANCELED, "200"),
                        tuple(Type.TRANSFER_OUT, "200"),
                        tuple(Type.WITHDRAWAL_CANCELED, "100"),
                        tuple(Type.WITHDRAWAL, "100"),
                        tuple(Type.DEPOSIT_CANCELED, "1000"),
                        tuple(Type.DEPOSIT, "1000"));
        // 이체 취소도 상대 계좌에는 반대 방향으로 보인다
        assertThat(firstPage(other, 10).items())
                .extracting(Item::type)
                .containsExactly(
                        Type.TRANSFER_OUT_CANCELED, Type.TRANSFER_OUT, Type.TRANSFER_IN_CANCELED, Type.TRANSFER_IN);
    }

    @Test
    void 내역의_거래번호로_그_거래를_취소할_수_있다() {
        // 고객은 내역에서 거래를 골라 취소한다. 이체는 전표 하나라 두 계좌에 같은 번호가 보인다
        String mine = accountService.open("홍길동").accountNumber();
        String other = accountService.open("김철수").accountNumber();
        accountService.deposit(newKey(), mine, new BigDecimal("1000"));
        accountService.transfer(newKey(), mine, other, new BigDecimal("200"));

        List<Item> items = firstPage(mine, 10).items();
        UUID transferNumber = items.getFirst().transactionNumber();

        assertThat(items)
                .extracting(Item::transactionNumber)
                .doesNotContainNull()
                .doesNotHaveDuplicates();
        assertThat(firstPage(other, 10).items().getFirst().transactionNumber()).isEqualTo(transferNumber);
        accountService.cancel(newKey(), mine, transferNumber);
        Item canceled = firstPage(mine, 10).items().getFirst();
        assertThat(canceled.type()).isEqualTo(Type.TRANSFER_OUT_CANCELED);
        // 취소 줄은 역분개 전표 자신의 번호다. 그 번호로는 다시 취소할 수 없다
        assertThat(canceled.transactionNumber()).isNotEqualTo(transferNumber);
        assertRejected(
                () -> accountService.cancel(newKey(), mine, canceled.transactionNumber()),
                ErrorCode.TRANSACTION_NOT_CANCELABLE);
    }

    @Test
    void 페이지를_넘기는_사이에_새_거래가_들어와도_같은_거래가_두_번_나오지_않는다() {
        String account = accountService.open("홍길동").accountNumber();
        for (String amount : new String[] {"100", "200", "300"}) {
            accountService.deposit(newKey(), account, new BigDecimal(amount));
        }

        TransactionPage first = firstPage(account, 2);
        // 고객이 첫 쪽을 보는 사이 새 입금이 들어온다
        accountService.deposit(newKey(), account, new BigDecimal("400"));
        TransactionPage second = nextPage(account, first, 2);

        List<String> seen = new ArrayList<>();
        for (TransactionPage page : List.of(first, second)) {
            page.items().forEach(item -> seen.add(item.amount().toPlainString()));
        }
        // 첫 쪽을 볼 때 있던 거래 세 건이 한 번씩만 나온다(새 거래는 처음 쪽을 다시 볼 때 보인다)
        assertThat(seen).containsExactly("300", "200", "100");
    }

    @Test
    void 없는_계좌면_ACCOUNT_NOT_FOUND() {
        assertRejected(() -> firstPage("100-9999999999", 10), ErrorCode.ACCOUNT_NOT_FOUND);
    }

    @Test
    void 마지막_쪽에는_다음_커서가_없다() {
        String account = accountService.open("홍길동").accountNumber();
        for (String amount : new String[] {"100", "200"}) {
            accountService.deposit(newKey(), account, new BigDecimal(amount));
        }

        TransactionPage first = firstPage(account, 1);
        TransactionPage second = nextPage(account, first, 1);

        assertThat(first.nextCursor()).isNotNull();
        assertThat(second.items())
                .extracting(item -> item.amount().toPlainString())
                .containsExactly("100");
        assertThat(second.nextCursor()).isNull(); // 남은 거래가 쪽 크기와 같아도 빈 쪽을 한 번 더 부르지 않는다
    }

    @Test
    void 쪽_크기는_1부터_100까지다() {
        String account = accountService.open("홍길동").accountNumber();

        for (int size : new int[] {0, -1, 101, Integer.MAX_VALUE}) {
            assertThatThrownBy(() -> firstPage(account, size)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(firstPage(account, 100).items()).isEmpty();
    }

    @Test
    void 거래가_없으면_빈_쪽이다() {
        String account = accountService.open("홍길동").accountNumber();

        TransactionPage page = firstPage(account, 10);

        assertThat(page.items()).isEmpty();
        assertThat(page.nextCursor()).isNull();
    }

    // 취소 서비스가 아직 없어(레슨 8a ④) 가장 최근 전표를 엔티티로 직접 역분개한다
    private void reverseLatestEntry() {
        JournalEntryEntity latest = entityManager
                .createQuery("SELECT e FROM JournalEntryEntity e ORDER BY e.id DESC", JournalEntryEntity.class)
                .setMaxResults(1)
                .getSingleResult();
        journalEntryRepository.save(latest.reverse(Instant.now()));
        entityManager.flush();
    }

    private TransactionPage firstPage(String accountNumber, int size) {
        return transactionHistoryQuery.findPage(accountNumber, null, size);
    }

    private TransactionPage nextPage(String accountNumber, TransactionPage previous, int size) {
        return transactionHistoryQuery.findPage(accountNumber, previous.nextCursor(), size);
    }
}
