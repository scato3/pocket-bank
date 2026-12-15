package com.pocketbank.account.domain;

import static com.pocketbank.TestCustomers.CUSTOMER;
import static com.pocketbank.TestIdempotencyKeys.newKey;
import static org.assertj.core.groups.Tuple.tuple;

import java.math.BigDecimal;
import java.util.List;
import org.assertj.core.groups.Tuple;

// 테스트 준비 단계용 계좌 개설·입금과 원장 줄 펼치기. 검증 대상인 호출에는 쓰지 않는다
final class AccountFixtures {

    private AccountFixtures() {}

    static String open(AccountService accountService) {
        return open(accountService, "홍길동");
    }

    static String open(AccountService accountService, String ownerName) {
        return accountService.open(newKey(), CUSTOMER, ownerName).accountNumber();
    }

    // 0 이하면 입금하지 않는다(입금이 거부된다)
    static String openWith(AccountService accountService, String amount) {
        String accountNumber = open(accountService);
        if (new BigDecimal(amount).signum() > 0) {
            deposit(accountService, accountNumber, amount);
        }
        return accountNumber;
    }

    static void deposit(AccountService accountService, String accountNumber, String amount) {
        accountService.deposit(newKey(), accountNumber, new BigDecimal(amount));
    }

    // 원장 줄을 (계정과목, 차대, 계좌 id, 금액) 튜플로 펼친다
    static List<Tuple> lines(JournalEntryEntity entry) {
        return entry.getLines().stream()
                .map(line -> tuple(
                        line.getLedgerAccount(),
                        line.getSide(),
                        line.getAccountId(),
                        line.getAmount().toPlainString()))
                .toList();
    }
}
