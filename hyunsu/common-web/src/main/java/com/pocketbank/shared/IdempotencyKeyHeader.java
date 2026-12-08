package com.pocketbank.shared;

// 돈이 움직이는 요청의 멱등키 헤더. 채널계가 받은 값을 내부 서비스에 그대로 넘긴다
public final class IdempotencyKeyHeader {

    public static final String NAME = "Idempotency-Key";
    // 255 는 저장 컬럼 길이와 같아야 한다. 따옴표로 감싼 값은 받지 않는다
    public static final String FORMAT = "[A-Za-z0-9_-]{1,255}";

    private IdempotencyKeyHeader() {}
}
