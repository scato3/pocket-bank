package com.pocketbank.account;

import java.util.Objects;

// 클라이언트가 요청마다 보내는 멱등키(레슨 9). String 대신 타입을 둬 deposit(키, 계좌번호, 금액)에서 키와 계좌번호를 바꿔 넣지 못하게 한다
// 형식(길이·허용 문자) 검증은 HTTP 입구(채널계)가 한다. 여기서는 비어 있지 않은지만 본다
// 빈 키를 받으면 키를 안 보낸 모든 요청이 키 하나를 같이 써서 남의 결과를 받는다
public record IdempotencyKey(String value) {

    public IdempotencyKey {
        Objects.requireNonNull(value, "value");
        if (value.isBlank()) {
            throw new IllegalArgumentException("idempotency key must not be blank");
        }
    }
}
