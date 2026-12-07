package com.pocketbank.account;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

// 계좌 거래 내역 한 쪽
// nextCursor 는 원장 줄 id(내부 id)다. 그대로 밖에 내보내지 않는다(채널계가 암호화)
public record TransactionPage(List<Item> items, Long nextCursor) {

    // 쪽 크기 상한. 범위는 채널계 요청 검증(@Min·@Max)만 거른다. 계정계는 다시 보지 않는다
    public static final int MAX_SIZE = 100;

    public TransactionPage {
        items = List.copyOf(items);
    }

    // 금액은 항상 양수이고 방향은 type 으로 나타낸다
    // 취소 줄(*_CANCELED)의 transactionNumber 는 역분개 전표 자신의 번호라 원거래와 다르고, 그 번호로는 취소할 수 없다
    public record Item(UUID transactionNumber, Type type, BigDecimal amount, Instant postedAt) {}

    // 취소된 거래는 원래 줄을 그대로 두고 취소 줄(*_CANCELED)이 따로 나온다
    public enum Type {
        DEPOSIT,
        WITHDRAWAL,
        TRANSFER_IN,
        TRANSFER_OUT,
        DEPOSIT_CANCELED,
        WITHDRAWAL_CANCELED,
        TRANSFER_IN_CANCELED,
        TRANSFER_OUT_CANCELED
    }
}
