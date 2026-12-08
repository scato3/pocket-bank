package com.pocketbank.transfer;

import java.time.Instant;
import java.util.UUID;

// 끝나지 않은 송금. 복구 작업이 닫을 대상이다
record OpenInterbankTransfer(UUID transactionId, InterbankTransferStatus status, Instant requestedAt) {}
