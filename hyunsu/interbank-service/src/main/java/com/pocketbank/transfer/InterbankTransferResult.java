package com.pocketbank.transfer;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

// 타행 송금 한 건의 지금 상태. 계좌 잔액은 계정계에 묻는다(송금 쪽은 잔액을 모른다)
// amount 는 보류가 정한 원 단위 금액이다. 보류 전(REQUESTED)이면 null
public record InterbankTransferResult(
        UUID transactionId, InterbankTransferStatus status, BigDecimal amount, Instant requestedAt) {}
