package com.pocketbank.account;

import com.pocketbank.account.domain.AccountService;
import com.pocketbank.account.domain.InterbankTransferService;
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
    private final InterbankTransferService interbankTransferService;
    private final TransactionHistoryQuery transactionHistoryQuery;

    AccountApi(
            AccountService accountService,
            InterbankTransferService interbankTransferService,
            TransactionHistoryQuery transactionHistoryQuery) {
        this.accountService = accountService;
        this.interbankTransferService = interbankTransferService;
        this.transactionHistoryQuery = transactionHistoryQuery;
    }

    public AccountResult open(String ownerName) {
        return accountService.open(ownerName);
    }

    // 돈이 움직이는 거래는 멱등키가 있어야만 부를 수 있다. 같은 키로 다시 오면 첫 결과를 돌려준다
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

    // 타행 송금은 두 번 부른다. 요청(보류) → 트랜잭션 밖에서 상대 은행 호출 → 결과 반영
    public InterbankTransferRequested requestInterbankTransfer(
            IdempotencyKey key,
            String fromAccountNumber,
            String toBankCode,
            String toAccountNumber,
            BigDecimal amount) {
        return interbankTransferService.requestInterbankTransfer(
                key, fromAccountNumber, toBankCode, toAccountNumber, amount);
    }

    public InterbankTransferResult completeInterbankTransfer(UUID transactionId, InterbankTransferOutcome outcome) {
        return interbankTransferService.completeInterbankTransfer(transactionId, outcome);
    }

    public List<OpenInterbankTransfer> openInterbankTransfers(Instant requestedBefore) {
        return interbankTransferService.findOpenInterbankTransfers(requestedBefore);
    }

    public boolean markInterbankTransferForReview(UUID transactionId) {
        return interbankTransferService.markInterbankTransferForReview(transactionId);
    }

    public InterbankTransferResult interbankTransfer(String accountNumber, UUID transactionId) {
        return interbankTransferService.interbankTransfer(accountNumber, transactionId);
    }

    public TransactionPage transactions(String accountNumber, Long cursor, int size) {
        return transactionHistoryQuery.findPage(accountNumber, cursor, size);
    }
}
