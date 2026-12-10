package com.pocketbank.account.domain;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 커밋 뒤 발행에서 빠진 거래 이벤트를 찾아 다시 보낸다. 원장이 정답이고, 알림 서비스가 받은 기록과 대조한다
// 함정: 전표 번호·posted_at 은 커밋 순서가 아니다. 지금까지를 확인하고 넘어가면 그 구간에서 늦게 커밋된 전표를 영영 건너뛴다
//       posted_at 은 트랜잭션 안에서 정해지고 트랜잭션은 상한 안에 끝나므로, 그보다 오래 지난 구간(lag)만 본다
// 구간마다 한 번만 확인한다. 다시 보낸 뒤 알림 서비스가 처리하지 못한 것(DLT)은 이 작업이 다시 보지 않는다
@Component
class TransactionEventReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(TransactionEventReconciliationJob.class);
    private static final int LOGGED_IDS = 20;

    private final TransactionEventCursor cursor;
    private final TransactionMessages messages;
    private final NotificationReceipts notificationReceipts;
    private final TransactionEventSender sender;
    private final AccountAlerts alerts;
    private final Clock clock;
    private final Duration lag;
    private final Duration maxWindow;

    TransactionEventReconciliationJob(
            TransactionEventCursor cursor,
            TransactionMessages messages,
            NotificationReceipts notificationReceipts,
            TransactionEventSender sender,
            AccountAlerts alerts,
            Clock clock,
            TransactionEventProperties properties,
            @Value("${spring.transaction.default-timeout}") Duration transactionTimeout) {
        this.cursor = cursor;
        this.messages = messages;
        this.notificationReceipts = notificationReceipts;
        this.sender = sender;
        this.alerts = alerts;
        this.clock = clock;
        this.lag = properties.reconciliation().lag();
        this.maxWindow = properties.reconciliation().maxWindow();
        requireLagCoversCommit(lag, transactionTimeout);
    }

    // 트랜잭션은 마지막 문장이 상한 직전이어도 그 뒤 유휴(idle_in_transaction_session_timeout, 상한과 같게 둔다)까지
    // 커밋이 늦을 수 있다. 상한의 두 배보다 길어야 한다
    static void requireLagCoversCommit(Duration lag, Duration transactionTimeout) {
        if (lag.compareTo(transactionTimeout.multipliedBy(2)) <= 0) {
            throw new IllegalStateException("transaction event reconciliation lag (" + lag
                    + ") must exceed twice the transaction timeout (" + transactionTimeout + ")");
        }
    }

    @Scheduled(cron = "${pocketbank.transaction-events.reconciliation.cron}", zone = "Asia/Seoul")
    @SchedulerLock(name = "transaction-event-reconciliation", lockAtMostFor = "PT5M")
    void run() throws InterruptedException, ExecutionException, TimeoutException {
        Instant from = cursor.checkedUntil();
        Instant settled = Instant.now(clock).minus(lag);
        Instant to = settled.isBefore(from.plus(maxWindow)) ? settled : from.plus(maxWindow);
        if (!to.isAfter(from)) {
            return;
        }
        List<UUID> posted = messages.postedBetween(from, to);
        if (!posted.isEmpty()) {
            Set<UUID> received = notificationReceipts.received(posted);
            republish(posted.stream().filter(id -> !received.contains(id)).toList());
        }
        cursor.advanceTo(to);
    }

    // 다 보낸 뒤에야 구간을 넘긴다. 하나라도 실패하면 예외로 끝나 다음 실행이 같은 구간을 다시 본다
    // 한꺼번에 보내고 함께 기다린다. 하나씩 기다리면 브로커가 느릴 때 잠금(lockAtMostFor)을 넘겨 다른 인스턴스와 겹친다
    private void republish(List<UUID> missing) throws InterruptedException, ExecutionException, TimeoutException {
        if (missing.isEmpty()) {
            return;
        }
        for (int from = 0; from < missing.size(); from += TransactionMessages.CHUNK) {
            List<UUID> chunk = missing.subList(from, Math.min(from + TransactionMessages.CHUNK, missing.size()));
            CompletableFuture<?>[] sends =
                    messages.find(chunk).stream().map(sender::send).toArray(CompletableFuture[]::new);
            CompletableFuture.allOf(sends).get(30, TimeUnit.SECONDS);
        }
        log.warn(
                "transaction events republished count={} first={}",
                missing.size(),
                missing.subList(0, Math.min(LOGGED_IDS, missing.size())));
        alerts.reportTransactionEventsRepublished(missing.size());
    }
}
