package com.pocketbank.account;

// 보류 상태. HELD 동안 그 금액은 지급 가능 잔액에서 빠진다
// VOIDED: 묶기 전에 무효로 표시한 보류 번호. 그 번호로는 묶을 수 없다
public enum HoldStatus {
    HELD,
    SETTLED,
    RELEASED,
    VOIDED
}
