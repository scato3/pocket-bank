package com.pocketbank.account;

import java.util.Objects;

// 클라이언트가 요청마다 보내는 멱등키. 형식 검증은 채널계가 하고 여기서는 비어 있지 않은지만 본다
// 빈 키를 받으면 키를 안 보낸 모든 요청이 키 하나를 같이 써서 남의 결과를 받는다
public record IdempotencyKey(String value) {

    public IdempotencyKey {
        Objects.requireNonNull(value, "value");
        if (value.isBlank()) {
            throw new IllegalArgumentException("idempotency key must not be blank");
        }
    }
}
