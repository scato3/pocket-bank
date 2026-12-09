package com.pocketbank.transfer;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 교차 대사: 계정계에 오래 묶인 보류 가운데 이 서비스의 송금 건이 없거나 이미 끝난 것을 찾아 알린다
// 송금 흐름은 계정계 반영 뒤에 송금 건을 닫아서 정상이면 0건이다. 나오면 아무도 풀지 않는 돈이라 사람이 확인한다
// 두 서비스의 DB 가 달라 SQL 조인으로 맞춰 보지 못한다. 계정계 API 로 보류 번호를 받아 이쪽 DB 와 비교한다
@Component
class HoldReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(HoldReconciliationJob.class);

    private final AccountHolds accountHolds;
    private final InterbankTransferStore store;
    private final InterbankAlerts alerts;
    private final Clock clock;
    private final Duration minAge;

    HoldReconciliationJob(
            AccountHolds accountHolds,
            InterbankTransferStore store,
            InterbankAlerts alerts,
            Clock clock,
            @Value("${pocketbank.hold-reconciliation.min-age}") Duration minAge) {
        this.accountHolds = accountHolds;
        this.store = store;
        this.alerts = alerts;
        this.clock = clock;
        this.minAge = minAge;
    }

    // 함정: 방금 묶인 보류는 송금 건이 아직 REQUESTED 라 열린 것으로 보인다. 오래된 것만 본다(minAge)
    @Scheduled(cron = "${pocketbank.hold-reconciliation.cron}", zone = "Asia/Seoul")
    @SchedulerLock(name = "hold-reconciliation", lockAtMostFor = "PT30M")
    void run() {
        List<UUID> held = accountHolds.heldBefore(Instant.now(clock).minus(minAge));
        List<UUID> mismatched = held.isEmpty() ? List.of() : store.findClosedOrMissing(held);
        if (mismatched.isEmpty()) {
            log.info("interbank hold reconciliation ok held={}", held.size());
            return;
        }
        log.error("interbank hold mismatch count={} holdIds={}", mismatched.size(), mismatched);
        alerts.reportHoldMismatch(mismatched.size());
    }
}
