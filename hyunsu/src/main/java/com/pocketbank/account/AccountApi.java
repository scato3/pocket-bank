package com.pocketbank.account;

import com.pocketbank.account.domain.AccountService;
import com.pocketbank.account.domain.TransactionHistoryQuery;
import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.stereotype.Component;

// 계정계의 정문
// 트랜잭션 경계는 서비스 메서드가 갖고 여기서는 전달만 한다. 여기에 readOnly 를 걸면 서비스가 읽기 전용
// 트랜잭션에 합류해 개설·입금·출금·이체의 쓰기가 실패한다 (AccountApiTest 가 개설·입금으로 확인)
@Component
public class AccountApi {

    private final AccountService accountService;
    private final TransactionHistoryQuery transactionHistoryQuery;

    AccountApi(AccountService accountService, TransactionHistoryQuery transactionHistoryQuery) {
        this.accountService = accountService;
        this.transactionHistoryQuery = transactionHistoryQuery;
    }

    public AccountResult open(String ownerName) {
        return accountService.open(ownerName);
    }

    // 돈이 움직이는 거래는 멱등키가 있어야만 부를 수 있다(레슨 9 사용자 결정). 같은 키로 다시 오면 첫 결과를 돌려준다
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

    public TransactionPage transactions(String accountNumber, Long cursor, int size) {
        return transactionHistoryQuery.findPage(accountNumber, cursor, size);
    }
}
