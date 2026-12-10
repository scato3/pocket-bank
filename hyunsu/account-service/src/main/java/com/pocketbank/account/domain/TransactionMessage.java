package com.pocketbank.account.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

// 밖(알림 서비스)으로 보내는 거래 이벤트. 고객 계좌별 돈의 움직임을 싣는다
// 함정: 필드를 바꾸면 받는 쪽이 읽지 못한다. 더하는 것만 하고, 빼거나 이름을 바꾸려면 새 토픽을 쓴다
record TransactionMessage(
        UUID transactionId, String type, Instant postedAt, LocalDate accountingDate, List<Movement> movements) {

    record Movement(String accountNumber, Direction direction, BigDecimal amount) {}

    enum Direction {
        IN,
        OUT
    }
}
