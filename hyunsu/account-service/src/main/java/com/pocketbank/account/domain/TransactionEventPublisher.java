package com.pocketbank.account.domain;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

// 커밋된 거래를 Kafka 로 보낸다. 요청 스레드가 아니라 이 발행 전용 스레드에서 보낸다
// 함정: 요청 스레드에서 보내면 브로커가 멈췄을 때 응답이 메타데이터 대기(max.block.ms)만큼 늦고, 예외가 이미 커밋된 거래를 실패로 답하게 한다
// 보내지 못한 거래(브로커 장애·큐 넘침·앱 종료)는 누락 대사(TransactionEventReconciliationJob)가 다시 보낸다
@Component
class TransactionEventPublisher implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(TransactionEventPublisher.class);

    private final TransactionMessages messages;
    private final TransactionEventSender sender;
    // 함정: 큐가 차면 버린다. 기다리게 하거나 예외를 던지면 커밋을 마친 요청 스레드가 막히거나 실패로 답한다
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
            2,
            2,
            0,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(10_000),
            Thread.ofPlatform().name("transaction-event-", 0).factory(),
            (task, pool) -> log.warn(
                    "transaction event dropped: {}", pool.isShutdown() ? "publisher stopped" : "publish queue full"));

    TransactionEventPublisher(TransactionMessages messages, TransactionEventSender sender) {
        this.messages = messages;
        this.sender = sender;
    }

    // 기본 단계가 AFTER_COMMIT 이다. 롤백된 거래는 여기 오지 않는다
    @TransactionalEventListener
    void afterCommit(TransactionPosted posted) {
        executor.execute(() -> publish(posted.transactionId()));
    }

    private void publish(UUID transactionId) {
        try {
            for (TransactionMessage message : messages.find(List.of(transactionId))) {
                sender.send(message).whenComplete((result, error) -> {
                    if (error != null) {
                        warnNotPublished(transactionId, error);
                    }
                });
            }
        } catch (RuntimeException e) {
            warnNotPublished(transactionId, e);
        }
    }

    private static void warnNotPublished(UUID transactionId, Throwable error) {
        log.warn(
                "transaction event not published transactionId={} error={}",
                transactionId,
                error.getClass().getSimpleName());
    }

    @Override
    public void destroy() throws InterruptedException {
        executor.shutdown();
        executor.awaitTermination(5, TimeUnit.SECONDS);
    }
}
