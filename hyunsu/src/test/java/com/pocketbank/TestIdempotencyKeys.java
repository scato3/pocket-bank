package com.pocketbank;

import com.pocketbank.account.IdempotencyKey;
import java.util.UUID;

// 돈이 움직이는 서비스는 멱등키가 있어야만 부를 수 있다(레슨 9). 테스트는 요청마다 새 키를 쓴다
// 같은 키를 일부러 다시 쓰는 테스트는 키를 직접 만들어 넘긴다
public final class TestIdempotencyKeys {

    private TestIdempotencyKeys() {}

    public static IdempotencyKey newKey() {
        return new IdempotencyKey(UUID.randomUUID().toString());
    }
}
