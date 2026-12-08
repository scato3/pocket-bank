package com.pocketbank.account;

// 상대 은행 응답을 계정계에 반영할 결과. 응답이 없거나 해석할 수 없으면 UNKNOWN 이다(실패가 아니다)
public enum InterbankTransferOutcome {
    SUCCEEDED,
    FAILED,
    UNKNOWN
}
