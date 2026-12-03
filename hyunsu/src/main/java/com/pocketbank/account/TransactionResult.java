package com.pocketbank.account;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

// 돈이 움직인 거래 하나의 결과. 계좌 상태(account)는 이 거래가 끝난 뒤의 값이다
// transactionId: 이번 거래의 전표 번호. 취소면 새로 남긴 역분개 전표의 번호다. 같은 멱등키로 다시 오면 처음 번호 그대로다
// originalTransactionId: 취소한 원거래 번호. 취소가 아니면 null
public record TransactionResult(
        UUID transactionId, UUID originalTransactionId, Instant postedAt, AccountResult account) {

    public TransactionResult {
        Objects.requireNonNull(transactionId, "transactionId");
        Objects.requireNonNull(postedAt, "postedAt");
        Objects.requireNonNull(account, "account");
    }
}
