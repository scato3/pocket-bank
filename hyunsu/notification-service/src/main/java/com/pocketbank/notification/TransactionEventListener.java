package com.pocketbank.notification;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

// 계정계 거래 이벤트를 받아 알림을 남긴다. 실패 처리는 KafkaErrorHandling
@Component
class TransactionEventListener {

    private static final Logger log = LoggerFactory.getLogger(TransactionEventListener.class);

    // 함정: 보내는 쪽이 필드를 더해도 읽는다. 모르는 필드로 실패하면 배포 순서에 따라 모든 메시지가 DLT 로 간다
    private static final JsonMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private static final Set<String> DIRECTIONS = Set.of("IN", "OUT");
    private static final BigDecimal AMOUNT_LIMIT = new BigDecimal("1E19");

    private final Notifications notifications;
    private final Clock clock;

    TransactionEventListener(Notifications notifications, Clock clock) {
        this.notifications = notifications;
        this.clock = clock;
    }

    @KafkaListener(topics = "${pocketbank.transaction-events.topic}", groupId = "notification-service")
    void onTransactionPosted(String message) {
        TransactionPosted posted = JSON.readValue(message, TransactionPosted.class);
        requireValid(posted);
        if (notifications.record(posted, Instant.now(clock))) {
            log.info(
                    "notifications created transactionId={} count={}",
                    posted.transactionId(),
                    posted.movements().size());
        } else {
            log.info("duplicate transaction event ignored transactionId={}", posted.transactionId());
        }
    }

    // DB 에 닿기 전에 독 메시지를 가린다(KafkaErrorHandling). 길이·자릿수는 received_transactions·notifications 컬럼과 맞춘다
    private static void requireValid(TransactionPosted posted) {
        if (posted == null
                || posted.transactionId() == null
                || posted.type() == null
                || posted.type().length() > 30
                || posted.postedAt() == null
                || posted.movements() == null) {
            throw new InvalidTransactionEventException("invalid transaction event");
        }
        for (TransactionPosted.Movement movement : posted.movements()) {
            if (movement == null
                    || movement.accountNumber() == null
                    || movement.accountNumber().length() > 20
                    // 함정: Set.of(..).contains(null) 은 false 가 아니라 NPE 다(NPE 는 끝없이 다시 시도된다)
                    || movement.direction() == null
                    || !DIRECTIONS.contains(movement.direction())
                    || !isWholePositiveAmount(movement.amount())) {
                throw new InvalidTransactionEventException("invalid transaction event movement");
            }
        }
    }

    // NUMERIC(19, 0): 소수가 있으면 DB 가 말없이 반올림하므로 여기서 막는다
    // 함정: 자릿수를 precision - scale 로 세면 1E+2147483647 에서 int 가 넘쳐 통과한다. 값으로 비교한다
    private static boolean isWholePositiveAmount(BigDecimal amount) {
        return amount != null
                && amount.signum() > 0
                && amount.stripTrailingZeros().scale() <= 0
                && amount.compareTo(AMOUNT_LIMIT) < 0;
    }
}
