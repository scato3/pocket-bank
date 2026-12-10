package com.pocketbank.notification;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

// 계정계가 보내는 거래 이벤트(pocketbank.account.transaction-posted). 서비스끼리 타입을 공유하지 않고 받는 쪽이 따로 둔다
record TransactionPosted(
        UUID transactionId, String type, Instant postedAt, LocalDate accountingDate, List<Movement> movements) {

    record Movement(String accountNumber, String direction, BigDecimal amount) {}
}
