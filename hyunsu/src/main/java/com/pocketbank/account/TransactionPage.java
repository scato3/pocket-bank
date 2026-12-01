package com.pocketbank.account;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

// 계좌 거래 내역 한 쪽. 계정계가 다른 모듈에 돌려주는 값이라 원장 엔티티를 싣지 않는다
// nextCursor 는 원장 줄 id(내부 id)다. 은행 전체 거래량을 짐작할 수 있어 외부에 내보낼 모양은 채널계에서 정한다(레슨 7 ③)
public record TransactionPage(List<Item> items, Long nextCursor) {

    // 쪽 크기 상한. 채널계 요청 검증(@Max)과 계정계 검사가 같은 값을 쓴다
    public static final int MAX_SIZE = 100;

    public TransactionPage {
        items = List.copyOf(items);
    }

    // 금액은 항상 양수이고 방향은 종류로 나타낸다(원장과 같은 규칙)
    // transactionNumber 는 전표의 거래번호(public_id)다. 취소할 때 이 번호로 거래를 가리킨다. 이체는 두 계좌에 같은 번호로 보인다
    // 취소 줄(*_CANCELED)은 역분개 전표 자신의 번호라 원거래와 다르고, 그 번호로는 취소할 수 없다(TRANSACTION_NOT_CANCELABLE)
    public record Item(UUID transactionNumber, Type type, BigDecimal amount, Instant postedAt) {}

    // 취소된 거래는 원래 줄을 그대로 두고 취소 줄(*_CANCELED)이 따로 나온다(레슨 8a 사용자 결정)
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
