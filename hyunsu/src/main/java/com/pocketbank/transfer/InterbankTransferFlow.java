package com.pocketbank.transfer;

import com.pocketbank.account.AccountApi;
import com.pocketbank.account.HoldResult;
import com.pocketbank.account.IdempotencyKey;
import com.pocketbank.external.ExternalBankApi;
import com.pocketbank.external.OutboundTransfer;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import com.pocketbank.shared.ErrorReporter;
import com.pocketbank.transfer.InterbankTransferStore.Claim;
import com.pocketbank.transfer.InterbankTransferStore.Outcome;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

// 타행 송금 흐름: 송금 건 선점 → 계정계 보류 → 상대 은행 호출 → 계정계 확정·해제 → 송금 건 닫기. 단계마다 따로 커밋한다
// 함정: 여기에 @Transactional 을 걸지 않는다. 상대 은행을 기다리는 동안 DB 커넥션과 잠금을 쥐게 된다
// 계정계 반영(확정·해제)을 송금 건보다 먼저 한다. 그 사이에 멈추면 송금 건이 열린 채 남고, 복구 작업이 같은 보류 번호로 다시 반영한다(멱등)
// 같은 멱등키로 다시 와도 다시 보내지 않고 지금 상태만 돌려준다. 닫는 건 복구 작업(resolve)이다
@Component
@EnableConfigurationProperties(InterbankRecoveryProperties.class)
public class InterbankTransferFlow {

    private static final Logger log = LoggerFactory.getLogger(InterbankTransferFlow.class);

    private final InterbankTransferStore store;
    private final AccountApi accountApi;
    private final ExternalBankApi externalBankApi;
    private final InterbankRecoveryProperties recoveryProperties;
    private final ErrorReporter errorReporter;
    private final Clock clock;

    InterbankTransferFlow(
            InterbankTransferStore store,
            AccountApi accountApi,
            ExternalBankApi externalBankApi,
            InterbankRecoveryProperties recoveryProperties,
            ErrorReporter errorReporter,
            Clock clock) {
        this.store = store;
        this.accountApi = accountApi;
        this.externalBankApi = externalBankApi;
        this.recoveryProperties = recoveryProperties;
        this.errorReporter = errorReporter;
        this.clock = clock;
    }

    // 보류가 거절되면(잔액 부족·한도·정지 등) 그 업무 오류를 그대로 던진다
    public InterbankTransferResult transfer(
            IdempotencyKey key,
            String fromAccountNumber,
            String toBankCode,
            String toAccountNumber,
            BigDecimal amount) {
        Claim claim = store.claim(key, fromAccountNumber, toBankCode, toAccountNumber, amount);
        if (!claim.created()) {
            // 보류 전이면 앞 요청이 아직 처리 중이다. 그 보류가 거절되면 이 송금 번호는 지워진다
            if (claim.transfer().status() == InterbankTransferStatus.REQUESTED) {
                throw new BusinessException(ErrorCode.INTERBANK_TRANSFER_IN_PROGRESS);
            }
            return claim.transfer();
        }
        UUID id = claim.transfer().transactionId();
        HoldResult hold;
        try {
            hold = accountApi.placeHold(id, fromAccountNumber, amount);
        } catch (BusinessException rejected) {
            store.deleteRequested(id);
            throw rejected;
        }
        InterbankTransferResult pending = store.markPending(id, hold.amount());
        // 함정: 보류가 늦어 복구 작업이 "보류 없음"으로 먼저 실패로 닫았을 수 있다. 그대로 보내면 돈이 나가고 고객은 실패로 받는다
        if (pending.status() != InterbankTransferStatus.PENDING) {
            accountApi.releaseHold(id);
            return pending;
        }
        return switch (externalBankApi.send(
                new OutboundTransfer(id, toBankCode, toAccountNumber, hold.amount(), pending.requestedAt()))) {
            case COMPLETED -> succeed(id);
            case REJECTED, NOT_DELIVERED -> fail(id);
            case UNKNOWN -> {
                errorReporter.reportInterbankOutcomeUnknown();
                yield store.complete(id, Outcome.UNKNOWN);
            }
        };
    }

    public InterbankTransferResult find(String accountNumber, UUID transactionId) {
        return store.find(accountNumber, transactionId);
    }

    // 끝나지 않은 송금을 닫는다. 다시 보내지 않는다
    // 함정: 시간이 지났다는 이유만으로 실패로 닫지 않는다. "요청 없음"도 처리 마감이 지난 뒤에만 실패다(조회가 원요청보다 먼저 닿았을 수 있다)
    void resolve(OpenInterbankTransfer transfer) {
        UUID id = transfer.transactionId();
        InterbankTransferStatus status = transfer.status();
        if (status == InterbankTransferStatus.REQUESTED) {
            // 보류 단계에서 멈췄다. 보류가 없으면 돈도 안 묶였고 보내지도 않았다
            Optional<HoldResult> hold = accountApi.findHold(id);
            if (hold.isEmpty()) {
                store.complete(id, Outcome.FAILED);
                return;
            }
            store.markPending(id, hold.get().amount());
            status = InterbankTransferStatus.PENDING;
        }
        Instant now = Instant.now(clock);
        switch (externalBankApi.inquire(id)) {
            case COMPLETED -> {
                succeed(id);
                return;
            }
            case REJECTED -> {
                fail(id);
                return;
            }
            case NOT_FOUND -> {
                if (now.isAfter(transfer.requestedAt().plus(recoveryProperties.notFoundFinalAfter()))) {
                    fail(id);
                    return;
                }
            }
            case UNKNOWN -> {}
        }
        if (now.isAfter(transfer.requestedAt().plus(recoveryProperties.manualReviewAfter()))) {
            if (store.markManualReview(id)) {
                log.error("interbank transfer needs manual review requestId={}", id);
                errorReporter.reportInterbankManualReview();
            }
            return;
        }
        // 이미 UNKNOWN 이면 바꿀 게 없다. 매 분 잠금 트랜잭션을 돌지 않는다
        if (status == InterbankTransferStatus.PENDING) {
            store.complete(id, Outcome.UNKNOWN);
        }
    }

    private InterbankTransferResult succeed(UUID id) {
        accountApi.settleHold(id);
        return store.complete(id, Outcome.SUCCEEDED);
    }

    private InterbankTransferResult fail(UUID id) {
        accountApi.releaseHold(id);
        return store.complete(id, Outcome.FAILED);
    }
}
