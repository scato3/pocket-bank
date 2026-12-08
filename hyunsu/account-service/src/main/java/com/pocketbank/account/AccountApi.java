package com.pocketbank.account;

import com.pocketbank.account.domain.AccountService;
import com.pocketbank.account.domain.HoldService;
import com.pocketbank.account.domain.TransactionHistoryQuery;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

// 계정계의 정문. 다른 모듈은 이것만 부른다
// 함정: 여기에 readOnly 트랜잭션을 걸면 서비스가 거기에 합류해 쓰기가 실패한다. 트랜잭션 경계는 서비스에 둔다
@Component
public class AccountApi {

    private final AccountService accountService;
    private final HoldService holdService;
    private final TransactionHistoryQuery transactionHistoryQuery;

    AccountApi(
            AccountService accountService, HoldService holdService, TransactionHistoryQuery transactionHistoryQuery) {
        this.accountService = accountService;
        this.holdService = holdService;
        this.transactionHistoryQuery = transactionHistoryQuery;
    }

    // 쓰기 요청(개설·돈이 움직이는 거래)은 멱등키가 있어야만 부를 수 있다. 같은 키로 다시 오면 첫 결과를 돌려준다
    public AccountResult open(IdempotencyKey key, String ownerName) {
        return accountService.open(key, ownerName);
    }

    public TransactionResult deposit(IdempotencyKey key, String accountNumber, BigDecimal amount) {
        return accountService.deposit(key, accountNumber, amount);
    }

    public TransactionResult withdraw(IdempotencyKey key, String accountNumber, BigDecimal amount) {
        return accountService.withdraw(key, accountNumber, amount);
    }

    public TransactionResult transfer(
            IdempotencyKey key, String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
        return accountService.transfer(key, fromAccountNumber, toAccountNumber, amount);
    }

    public AccountResult suspend(String accountNumber) {
        return accountService.suspend(accountNumber);
    }

    public AccountResult reactivate(String accountNumber) {
        return accountService.reactivate(accountNumber);
    }

    public AccountResult close(String accountNumber) {
        return accountService.close(accountNumber);
    }

    public TransactionResult cancel(IdempotencyKey key, String accountNumber, UUID transactionNumber) {
        return accountService.cancel(key, accountNumber, transactionNumber);
    }

    // 지급 보류(타행 송금 등). 보류 번호로 멱등하다
    public HoldResult placeHold(UUID holdId, String accountNumber, BigDecimal amount) {
        return holdService.place(holdId, accountNumber, amount);
    }

    public HoldResult settleHold(UUID holdId) {
        return holdService.settle(holdId);
    }

    public HoldResult releaseHold(UUID holdId) {
        return holdService.release(holdId);
    }

    public HoldResult voidHold(UUID holdId) {
        return holdService.voidHold(holdId);
    }

    public List<UUID> findHeldBefore(Instant heldBefore) {
        return holdService.findHeldBefore(heldBefore);
    }

    public TransactionPage transactions(String accountNumber, Long cursor, int size) {
        return transactionHistoryQuery.findPage(accountNumber, cursor, size);
    }
}
