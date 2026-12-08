package com.pocketbank.account;

import java.time.Instant;
import java.util.UUID;

// 아직 끝나지 않은(돈이 보류된) 타행 송금. 복구 작업이 상대 은행에 조회할 대상이다
public record OpenInterbankTransfer(UUID transactionId, InterbankTransferStatus status, Instant requestedAt) {}
