package com.pocketbank.transfer;

import com.pocketbank.shared.ErrorReporter;
import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 끝나지 않은 타행 송금을 닫는다: 보류 단계에서 멈춘 송금은 보류를 확인하고, 나머지는 상대 은행에 조회한다
// 앱이 중간에 죽어 남은 송금도 여기서 닫힌다
// 함정: 인스턴스가 둘이면 같은 송금을 두 번 조회한다. 결과 반영은 송금 건 잠금으로 한 번만 되지만 조회가 겹친다(ShedLock 으로 막는다)
@Component
class InterbankTransferRecoveryJob {

    private static final Logger log = LoggerFactory.getLogger(InterbankTransferRecoveryJob.class);

    private final InterbankTransferStore store;
    private final InterbankTransferFlow flow;
    private final InterbankRecoveryProperties properties;
    private final ErrorReporter errorReporter;
    private final Clock clock;

    InterbankTransferRecoveryJob(
            InterbankTransferStore store,
            InterbankTransferFlow flow,
            InterbankRecoveryProperties properties,
            ErrorReporter errorReporter,
            Clock clock) {
        this.store = store;
        this.flow = flow;
        this.properties = properties;
        this.errorReporter = errorReporter;
        this.clock = clock;
    }

    // 한 건이 실패해도 나머지는 조회한다
    @Scheduled(cron = "${pocketbank.interbank-recovery.cron}", zone = "Asia/Seoul")
    void recover() {
        Instant requestedBefore = Instant.now(clock).minus(properties.minAge());
        for (OpenInterbankTransfer transfer : store.findOpen(requestedBefore)) {
            try {
                flow.resolve(transfer);
            } catch (RuntimeException e) {
                log.error("interbank recovery failed requestId={}", transfer.transactionId(), e);
                errorReporter.reportUnexpected(e);
            }
        }
    }
}
