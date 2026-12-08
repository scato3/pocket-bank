package com.pocketbank.external;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

// 상대 은행에 보내는 송금 요청. requestId 가 같으면 상대 은행은 한 번만 처리한다
// requestedAt: 상대 은행 규격상 이 시각부터 처리 마감(10분)이 지난 요청은 처리하지 않는다
public record OutboundTransfer(
        UUID requestId, String bankCode, String accountNumber, BigDecimal amount, Instant requestedAt) {}
