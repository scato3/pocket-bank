package com.pocketbank.account;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

// 타행 송금 한 건의 현재 상태와 보내는 계좌의 잔액. availableBalance 는 보류 금액을 뺀 지급 가능 잔액이다
public record InterbankTransferResult(
        UUID transactionId,
        InterbankTransferStatus status,
        BigDecimal amount,
        Instant requestedAt,
        BigDecimal balance,
        BigDecimal availableBalance) {}
