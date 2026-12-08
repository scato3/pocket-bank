package com.pocketbank.external;

// 상대 은행 송금 조회 결과
// NOT_FOUND: 상대에 그 요청 번호가 없다(404 + {"status":"NOT_FOUND"}). 조회가 원요청보다 먼저 닿았을 수 있어, 처리 마감이 지나기 전에는 실패가 아니다
// 조회 자체가 실패하면(연결·타임아웃·5xx) UNKNOWN 이다. 송금과 달리 연결 실패도 "안 보냄"의 근거가 되지 않는다
public enum InquiryOutcome {
    COMPLETED,
    REJECTED,
    NOT_FOUND,
    UNKNOWN
}
