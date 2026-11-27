package com.pocketbank.account;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

// 계좌 거래 내역 한 쪽. 계정계가 다른 모듈에 돌려주는 값이라 원장 엔티티를 싣지 않는다
// nextCursor 는 원장 줄 id(내부 id)다. 은행 전체 거래량을 짐작할 수 있어 외부에 내보낼 모양은 채널계에서 정한다(레슨 7 ③)
public record TransactionPage(List<Item> items, Long nextCursor) {

    public TransactionPage {
        items = List.copyOf(items);
    }

    // 금액은 항상 양수이고 방향은 종류로 나타낸다(원장과 같은 규칙)
    public record Item(Type type, BigDecimal amount, Instant postedAt) {}

    public enum Type {
        DEPOSIT,
        WITHDRAWAL,
        TRANSFER_IN,
        TRANSFER_OUT
    }
}
