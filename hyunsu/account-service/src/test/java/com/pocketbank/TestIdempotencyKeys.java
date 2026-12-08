package com.pocketbank;

import com.pocketbank.account.IdempotencyKey;
import java.util.UUID;

// 요청마다 새 멱등키. 같은 키를 다시 쓰는 테스트는 키를 직접 만들어 넘긴다
public final class TestIdempotencyKeys {

    private TestIdempotencyKeys() {}

    public static IdempotencyKey newKey() {
        return new IdempotencyKey(UUID.randomUUID().toString());
    }
}
