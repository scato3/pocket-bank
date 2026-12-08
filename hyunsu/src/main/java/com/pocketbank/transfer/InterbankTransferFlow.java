package com.pocketbank.transfer;

import com.pocketbank.account.AccountApi;
import com.pocketbank.account.IdempotencyKey;
import com.pocketbank.account.InterbankTransferOutcome;
import com.pocketbank.account.InterbankTransferRequested;
import com.pocketbank.account.InterbankTransferResult;
import com.pocketbank.account.InterbankTransferStatus;
import com.pocketbank.account.OpenInterbankTransfer;
import com.pocketbank.external.ExternalBankApi;
import com.pocketbank.external.OutboundTransfer;
import com.pocketbank.external.TransferOutcome;
import com.pocketbank.shared.ErrorReporter;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

// 타행 송금 흐름: 계정계에 보류 → 대외계로 상대 은행 호출 → 결과를 계정계에 반영. 세 단계가 각자 커밋한다
// 함정: 여기에 @Transactional 을 걸지 않는다. 상대 은행을 기다리는 동안 DB 커넥션과 계좌 잠금을 쥐게 된다
// 결과 반영 전에 앱이 죽으면 송금 건이 PENDING(보류 유지)으로 남는다. 같은 멱등키로 다시 와도 다시 보내지 않고 지금 상태만 돌려준다. 닫는 건 복구 작업(resolve)이다
@Component
@EnableConfigurationProperties(InterbankRecoveryProperties.class)
public class InterbankTransferFlow {

    private static final Logger log = LoggerFactory.getLogger(InterbankTransferFlow.class);

    private final AccountApi accountApi;
    private final ExternalBankApi externalBankApi;
    private final InterbankRecoveryProperties recoveryProperties;
    private final ErrorReporter errorReporter;
    private final Clock clock;

    InterbankTransferFlow(
            AccountApi accountApi,
            ExternalBankApi externalBankApi,
            InterbankRecoveryProperties recoveryProperties,
            ErrorReporter errorReporter,
            Clock clock) {
        this.accountApi = accountApi;
        this.externalBankApi = externalBankApi;
        this.recoveryProperties = recoveryProperties;
        this.errorReporter = errorReporter;
        this.clock = clock;
    }

    public InterbankTransferResult transfer(
            IdempotencyKey key,
            String fromAccountNumber,
            String toBankCode,
            String toAccountNumber,
            BigDecimal amount) {
        InterbankTransferRequested request =
                accountApi.requestInterbankTransfer(key, fromAccountNumber, toBankCode, toAccountNumber, amount);
        InterbankTransferResult requested = request.transfer();
        if (!request.created()) {
            return requested;
        }
        TransferOutcome outcome = externalBankApi.send(new OutboundTransfer(
                requested.transactionId(), toBankCode, toAccountNumber, requested.amount(), requested.requestedAt()));
        InterbankTransferOutcome result =
                switch (outcome) {
                    case COMPLETED -> InterbankTransferOutcome.SUCCEEDED;
                    case REJECTED, NOT_DELIVERED -> InterbankTransferOutcome.FAILED;
                    case UNKNOWN -> InterbankTransferOutcome.UNKNOWN;
                };
        if (result == InterbankTransferOutcome.UNKNOWN) {
            errorReporter.reportInterbankOutcomeUnknown();
        }
        return accountApi.completeInterbankTransfer(requested.transactionId(), result);
    }

    // 끝나지 않은 송금을 상대 은행에 조회해 닫는다. 다시 보내지 않는다
    // 함정: 시간이 지났다는 이유만으로 실패로 닫지 않는다. "요청 없음"도 처리 마감이 지난 뒤에만 실패다(조회가 원요청보다 먼저 닿았을 수 있다)
    public void resolve(OpenInterbankTransfer transfer) {
        Instant now = Instant.now(clock);
        InterbankTransferOutcome outcome =
                switch (externalBankApi.inquire(transfer.transactionId())) {
                    case COMPLETED -> InterbankTransferOutcome.SUCCEEDED;
                    case REJECTED -> InterbankTransferOutcome.FAILED;
                    case NOT_FOUND ->
                        now.isAfter(transfer.requestedAt().plus(recoveryProperties.notFoundFinalAfter()))
                                ? InterbankTransferOutcome.FAILED
                                : InterbankTransferOutcome.UNKNOWN;
                    case UNKNOWN -> InterbankTransferOutcome.UNKNOWN;
                };
        if (outcome != InterbankTransferOutcome.UNKNOWN) {
            accountApi.completeInterbankTransfer(transfer.transactionId(), outcome);
            return;
        }
        if (now.isAfter(transfer.requestedAt().plus(recoveryProperties.manualReviewAfter()))) {
            if (accountApi.markInterbankTransferForReview(transfer.transactionId())) {
                log.error("interbank transfer needs manual review requestId={}", transfer.transactionId());
                errorReporter.reportInterbankManualReview();
            }
            return;
        }
        // 이미 UNKNOWN 이면 바꿀 게 없다. 매 분 잠금 트랜잭션을 돌지 않는다
        if (transfer.status() == InterbankTransferStatus.PENDING) {
            accountApi.completeInterbankTransfer(transfer.transactionId(), InterbankTransferOutcome.UNKNOWN);
        }
    }
}
