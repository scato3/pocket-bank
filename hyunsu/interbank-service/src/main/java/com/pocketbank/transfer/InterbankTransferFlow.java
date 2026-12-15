package com.pocketbank.transfer;

import com.pocketbank.external.ExternalBankApi;
import com.pocketbank.external.OutboundTransfer;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import com.pocketbank.transfer.AccountHolds.Hold;
import com.pocketbank.transfer.InterbankTransferStore.Claim;
import com.pocketbank.transfer.InterbankTransferStore.Outcome;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

// 타행 송금 흐름: 송금 건 선점 → 계정계 보류 → 상대 은행 호출 → 계정계 확정·해제 → 송금 건 닫기. 단계마다 따로 커밋한다
// 함정: 여기에 @Transactional 을 걸지 않는다. 상대 은행·계정계를 기다리는 동안 DB 커넥션과 잠금을 쥐게 된다
// 계정계 반영(확정·해제)을 송금 건보다 먼저 한다. 그 사이에 멈추면 송금 건이 열린 채 남고, 복구 작업이 같은 보류 번호로 다시 반영한다(멱등)
// 같은 멱등키로 다시 와도 다시 보내지 않고 지금 상태만 돌려준다. 닫는 건 복구 작업(resolve)이다
@Component
@EnableConfigurationProperties(InterbankRecoveryProperties.class)
public class InterbankTransferFlow {

    private static final Logger log = LoggerFactory.getLogger(InterbankTransferFlow.class);

    private final InterbankTransferStore store;
    private final AccountHolds accountHolds;
    private final ExternalBankApi externalBankApi;
    private final InterbankRecoveryProperties recoveryProperties;
    private final InterbankAlerts alerts;
    private final Clock clock;

    InterbankTransferFlow(
            InterbankTransferStore store,
            AccountHolds accountHolds,
            ExternalBankApi externalBankApi,
            InterbankRecoveryProperties recoveryProperties,
            InterbankAlerts alerts,
            Clock clock) {
        this.store = store;
        this.accountHolds = accountHolds;
        this.externalBankApi = externalBankApi;
        this.recoveryProperties = recoveryProperties;
        this.alerts = alerts;
        this.clock = clock;
    }

    // 보류가 거절되면(잔액 부족·한도·정지·락 충돌 등) 그 업무 오류를 그대로 던진다
    public InterbankTransferResult transfer(
            String idempotencyKey,
            UUID customerId,
            String fromAccountNumber,
            String toBankCode,
            String toAccountNumber,
            BigDecimal amount) {
        Claim claim = store.claim(idempotencyKey, customerId, fromAccountNumber, toBankCode, toAccountNumber, amount);
        if (!claim.created()) {
            // 보류 전이면 앞 요청이 아직 처리 중이다. 그 보류가 거절되면 이 송금 번호는 지워진다
            if (claim.transfer().status() == InterbankTransferStatus.REQUESTED) {
                throw new BusinessException(ErrorCode.INTERBANK_TRANSFER_IN_PROGRESS);
            }
            return claim.transfer();
        }
        UUID id = claim.transfer().transactionId();
        Hold hold;
        try {
            hold = accountHolds.place(id, customerId, fromAccountNumber, amount);
        } catch (BusinessException rejected) {
            // 복구 작업이 먼저 "보류 없음"으로 무효를 남겼다. 송금 건은 그쪽이 닫는다
            if (rejected.errorCode() == ErrorCode.HOLD_VOIDED) {
                return store.get(id);
            }
            store.deleteRequested(id);
            throw rejected;
        } catch (RestClientException unknown) {
            // 묶였는지 모른다. 송금 건을 REQUESTED 로 두면 복구 작업이 무효 기록으로 확정한다(묶였으면 이어서 닫는다)
            log.warn(
                    "hold outcome unknown requestId={} error={}",
                    id,
                    unknown.getClass().getSimpleName());
            return claim.transfer();
        }
        // 함정: 묶은 뒤 이 스레드가 멈춘 사이 복구 작업이 송금 건을 먼저 옮겼을 수 있다. 그쪽이 "보내지 않음"으로 닫으니 여기서 보내면 돈이 나가고 고객은 실패로 받는다
        if (!store.markPending(id, hold.amount())) {
            return closeOrLeave(id, () -> accountHolds.release(id));
        }
        return switch (externalBankApi.send(new OutboundTransfer(
                id, toBankCode, toAccountNumber, hold.amount(), claim.transfer().requestedAt()))) {
            case COMPLETED -> closeOrLeave(id, () -> succeed(id));
            case REJECTED, NOT_DELIVERED -> closeOrLeave(id, () -> fail(id));
            case UNKNOWN -> {
                alerts.reportOutcomeUnknown();
                yield store.complete(id, Outcome.UNKNOWN);
            }
        };
    }

    public InterbankTransferResult find(UUID customerId, String accountNumber, UUID transactionId) {
        return store.find(customerId, accountNumber, transactionId);
    }

    // 끝나지 않은 송금을 닫는다. 다시 보내지 않는다
    // 함정: 시간이 지났다는 이유만으로 실패로 닫지 않는다. "요청 없음"도 처리 마감이 지난 뒤에만 실패다(조회가 원요청보다 먼저 닿았을 수 있다)
    void resolve(OpenInterbankTransfer transfer) {
        UUID id = transfer.transactionId();
        InterbankTransferStatus status = transfer.status();
        if (status == InterbankTransferStatus.REQUESTED) {
            // 보류 단계에서 멈췄다. 무효로 남기면 늦게 오는 묶기도 막혀 "돈이 안 묶였다"가 확정된다
            Hold hold = accountHolds.voidHold(id);
            if (hold.status() == AccountHolds.Status.VOIDED) {
                store.complete(id, Outcome.FAILED);
                return;
            }
            // 묶였다. 이 작업이 송금 건을 옮기면 요청 경로는 보내지 않으니 바로 풀고 실패로 닫는다
            if (store.markPending(id, hold.amount())) {
                fail(id);
                return;
            }
            // 요청 경로가 먼저 옮겼다. 상대 은행에 보냈을 수 있으니 조회로 닫는다
            InterbankTransferResult current = store.get(id);
            if (current.status() == InterbankTransferStatus.SUCCEEDED
                    || current.status() == InterbankTransferStatus.FAILED) {
                return;
            }
            status = current.status();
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
                alerts.reportManualReview();
            }
            return;
        }
        // 이미 UNKNOWN 이면 바꿀 게 없다. 매 분 잠금 트랜잭션을 돌지 않는다
        if (status == InterbankTransferStatus.PENDING) {
            store.complete(id, Outcome.UNKNOWN);
        }
    }

    private InterbankTransferResult succeed(UUID id) {
        accountHolds.settle(id);
        return store.complete(id, Outcome.SUCCEEDED);
    }

    private InterbankTransferResult fail(UUID id) {
        accountHolds.release(id);
        return store.complete(id, Outcome.FAILED);
    }

    // 요청 경로에서 계정계 반영이 끝나지 않으면(응답 없음·락 충돌 등) 송금 건을 열린 채 두고 지금 상태를 돌려준다. 복구 작업이 같은 보류 번호로 마저 닫는다
    // 함정: 업무 오류(409 다시 시도 등)를 고객에게 넘기지 않는다. 상대 은행에는 이미 보냈다. 새 키로 다시 보내면 두 번 나간다
    private InterbankTransferResult closeOrLeave(UUID id, Runnable close) {
        try {
            close.run();
        } catch (BusinessException | RestClientException notApplied) {
            log.warn(
                    "hold update not applied requestId={} error={}",
                    id,
                    notApplied instanceof BusinessException b
                            ? b.errorCode()
                            : notApplied.getClass().getSimpleName());
        }
        return store.get(id);
    }
}
