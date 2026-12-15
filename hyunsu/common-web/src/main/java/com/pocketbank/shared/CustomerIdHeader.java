package com.pocketbank.shared;

// 요청한 고객 id(채널계 로그인 사용자 id) 헤더. 채널계가 검증한 access token 의 sub 로만 채운다
// 함정: 내부 서비스는 이 값을 믿는다(내부망 신뢰). 채널계가 고객이 보낸 같은 이름의 헤더를 넘기면 남의 계좌를 쓸 수 있다
public final class CustomerIdHeader {

    public static final String NAME = "X-Customer-Id";

    private CustomerIdHeader() {}
}
