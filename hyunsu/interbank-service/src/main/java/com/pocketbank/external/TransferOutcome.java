package com.pocketbank.external;

// 상대 은행 호출 결과. 실패는 상대가 거절했거나(REJECTED) 요청이 상대에 닿지 않은 것(NOT_DELIVERED)만이다
// 함정: 응답을 못 받은 타임아웃은 UNKNOWN 이다. 상대가 이미 입금했을 수 있어 실패로 보고 돈을 풀면 두 번 나간다
public enum TransferOutcome {
    COMPLETED,
    REJECTED,
    NOT_DELIVERED,
    UNKNOWN
}
