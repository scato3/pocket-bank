package com.pocketbank.account;

import com.pocketbank.account.domain.AccountLocks;
import com.pocketbank.account.domain.AccountService;
import com.pocketbank.account.domain.CustomerAccounts;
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
    private final AccountLocks accountLocks;
    private final CustomerAccounts customerAccounts;

    AccountApi(
            AccountService accountService,
            HoldService holdService,
            TransactionHistoryQuery transactionHistoryQuery,
            AccountLocks accountLocks,
            CustomerAccounts customerAccounts) {
        this.accountService = accountService;
        this.holdService = holdService;
        this.transactionHistoryQuery = transactionHistoryQuery;
        this.accountLocks = accountLocks;
        this.customerAccounts = customerAccounts;
    }

    // 쓰기 요청(개설·돈이 움직이는 거래)은 멱등키가 있어야만 부를 수 있다. 같은 키로 다시 오면 첫 결과를 돌려준다
    public AccountResult open(IdempotencyKey key, UUID customerId, String ownerName) {
        return accountService.open(key, customerId, ownerName);
    }

    public List<AccountResult> accounts(UUID customerId) {
        return customerAccounts.findAll(customerId);
    }

    // 계좌번호로 들어오는 요청은 멱등 선점·잠금보다 먼저 주인을 본다. 남의 계좌 요청은 락도 멱등 기록도 남기지 않는다
    // 함정: 멱등 재생(같은 키로 다시 온 요청)도 이 확인을 지난다. 선점 뒤에 보면 남이 키를 알아낼 때 첫 결과를 받아 간다
    public TransactionResult deposit(UUID customerId, IdempotencyKey key, String accountNumber, BigDecimal amount) {
        customerAccounts.requireOwner(customerId, accountNumber);
        return accountLocks.withAccounts(() -> accountService.deposit(key, accountNumber, amount), accountNumber);
    }

    public TransactionResult withdraw(UUID customerId, IdempotencyKey key, String accountNumber, BigDecimal amount) {
        customerAccounts.requireOwner(customerId, accountNumber);
        return accountLocks.withAccounts(() -> accountService.withdraw(key, accountNumber, amount), accountNumber);
    }

    // 보내는 계좌만 내 것이어야 한다. 받는 계좌는 누구 것이든 된다
    public TransactionResult transfer(
            UUID customerId, IdempotencyKey key, String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
        customerAccounts.requireOwner(customerId, fromAccountNumber);
        return accountLocks.withAccounts(
                () -> accountService.transfer(key, fromAccountNumber, toAccountNumber, amount),
                fromAccountNumber,
                toAccountNumber);
    }

    public AccountResult suspend(UUID customerId, String accountNumber) {
        customerAccounts.requireOwner(customerId, accountNumber);
        return accountService.suspend(accountNumber);
    }

    public AccountResult reactivate(UUID customerId, String accountNumber) {
        customerAccounts.requireOwner(customerId, accountNumber);
        return accountService.reactivate(accountNumber);
    }

    public AccountResult close(UUID customerId, String accountNumber) {
        customerAccounts.requireOwner(customerId, accountNumber);
        return accountService.close(accountNumber);
    }

    public TransactionResult cancel(UUID customerId, IdempotencyKey key, String accountNumber, UUID transactionNumber) {
        customerAccounts.requireOwner(customerId, accountNumber);
        // 상대 계좌(이체 취소)는 원전표를 읽어야 알 수 있어 요청 계좌만 잡는다. 상대 계좌는 DB 락이 맡는다
        return accountLocks.withAccounts(
                () -> accountService.cancel(key, accountNumber, transactionNumber), accountNumber);
    }

    // 지급 보류(타행 송금 등). 보류 번호로 멱등하다. 확정·해제·무효는 복구 작업도 부르는 보류 번호 단위 처리라 주인을 보지 않는다
    public HoldResult placeHold(UUID customerId, UUID holdId, String accountNumber, BigDecimal amount) {
        customerAccounts.requireOwner(customerId, accountNumber);
        return accountLocks.withAccounts(() -> holdService.place(holdId, accountNumber, amount), accountNumber);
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

    public TransactionPage transactions(UUID customerId, String accountNumber, Long cursor, int size) {
        customerAccounts.requireOwner(customerId, accountNumber);
        return transactionHistoryQuery.findPage(accountNumber, cursor, size);
    }
}
