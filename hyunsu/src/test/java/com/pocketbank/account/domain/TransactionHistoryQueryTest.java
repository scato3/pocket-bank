package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;

import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.TransactionPage;
import com.pocketbank.account.TransactionPage.Item;
import com.pocketbank.account.TransactionPage.Type;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
    TestcontainersConfiguration.class,
    AccountService.class,
    TransactionHistoryQuery.class,
    TransactionHistoryQueryTest.ClockConfig.class
})
class TransactionHistoryQueryTest {

    @TestConfiguration
    static class ClockConfig {
        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }
    }

    @Autowired
    AccountService accountService;

    @Autowired
    TransactionHistoryQuery transactionHistoryQuery;

    @Test
    void 최근_거래부터_종류와_금액을_돌려준다() {
        String mine = accountService.open("홍길동").accountNumber();
        String other = accountService.open("김철수").accountNumber();
        accountService.deposit(mine, new BigDecimal("1000"));
        accountService.withdraw(mine, new BigDecimal("100"));
        accountService.transfer(mine, other, new BigDecimal("200"));
        accountService.transfer(other, mine, new BigDecimal("50"));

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
    void 페이지를_넘기는_사이에_새_거래가_들어와도_같은_거래가_두_번_나오지_않는다() {
        String account = accountService.open("홍길동").accountNumber();
        for (String amount : new String[] {"100", "200", "300"}) {
            accountService.deposit(account, new BigDecimal(amount));
        }

        TransactionPage first = firstPage(account, 2);
        // 고객이 첫 쪽을 보는 사이 새 입금이 들어온다
        accountService.deposit(account, new BigDecimal("400"));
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
        assertThatThrownBy(() -> firstPage("100-9999999999", 10))
                .isInstanceOfSatisfying(
                        BusinessException.class, e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.ACCOUNT_NOT_FOUND));
    }

    @Test
    void 마지막_쪽에는_다음_커서가_없다() {
        String account = accountService.open("홍길동").accountNumber();
        for (String amount : new String[] {"100", "200"}) {
            accountService.deposit(account, new BigDecimal(amount));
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

    private TransactionPage firstPage(String accountNumber, int size) {
        return transactionHistoryQuery.findPage(accountNumber, null, size);
    }

    private TransactionPage nextPage(String accountNumber, TransactionPage previous, int size) {
        return transactionHistoryQuery.findPage(accountNumber, previous.nextCursor(), size);
    }
}
