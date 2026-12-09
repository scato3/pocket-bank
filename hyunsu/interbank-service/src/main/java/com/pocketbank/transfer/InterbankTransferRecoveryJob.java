package com.pocketbank.transfer;

import com.pocketbank.shared.ErrorReporter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 끝나지 않은 타행 송금을 닫는다: 보류 단계에서 멈춘 송금은 보류를 확인하고, 나머지는 상대 은행에 조회한다
// 앱이 중간에 죽어 남은 송금도 여기서 닫힌다
@Component
class InterbankTransferRecoveryJob {

    private static final Logger log = LoggerFactory.getLogger(InterbankTransferRecoveryJob.class);
    // 마지막 한 건(계정계 5초 + 상대 은행 조회 수 초)이 잠금 5분 안에 끝나도록 1분 남긴다
    private static final Duration MAX_RUN = Duration.ofMinutes(4);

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
    // 인스턴스가 둘이면 같은 송금을 두 번 조회한다(결과 반영은 송금 건 잠금으로 한 번). 잠금으로 한 곳에서만 돈다
    // 잠근 인스턴스가 죽으면 lockAtMostFor 동안 복구가 멈춰 묶인 돈이 그만큼 늦게 풀린다. 그래서 짧게 둔다
    // 함정: 상대 은행이 멈추면 한 건에 수 초씩 걸려 200건이면 잠금(5분)을 넘긴다. MAX_RUN 이 지나면 남은 건은 다음 회차로 넘긴다
    @Scheduled(cron = "${pocketbank.interbank-recovery.cron}", zone = "Asia/Seoul")
    @SchedulerLock(name = "interbank-recovery", lockAtMostFor = "PT5M")
    void recover() {
        Instant started = Instant.now(clock);
        Instant requestedBefore = started.minus(properties.minAge());
        for (OpenInterbankTransfer transfer : store.findOpen(requestedBefore)) {
            if (!Instant.now(clock).isBefore(started.plus(MAX_RUN))) {
                log.warn("interbank recovery stopped at time limit, rest next run");
                return;
            }
            try {
                flow.resolve(transfer);
            } catch (RuntimeException e) {
                log.error("interbank recovery failed requestId={}", transfer.transactionId(), e);
                errorReporter.reportUnexpected(e);
            }
        }
    }
}
