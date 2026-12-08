package com.pocketbank.account;

// 보류 상태. HELD 동안 그 금액은 지급 가능 잔액에서 빠진다
public enum HoldStatus {
    HELD,
    SETTLED,
    RELEASED
}
