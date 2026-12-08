package com.pocketbank.account;

// 계좌 상태. 상태를 더하면 DB 의 CHECK 제약도 새 마이그레이션으로 바꾼다
public enum AccountStatus {
    ACTIVE,
    SUSPENDED,
    CLOSED // 행을 지우지 않고 상태만 바꾼다. 원장 줄이 계좌를 참조하고 있어 거래 기록이 남아야 한다
}
