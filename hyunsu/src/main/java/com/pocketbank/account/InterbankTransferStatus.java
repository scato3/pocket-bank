package com.pocketbank.account;

// 타행 송금 상태. PENDING·UNKNOWN·MANUAL_REVIEW 면 돈이 보류돼 있다(전이는 InterbankTransferEntity)
public enum InterbankTransferStatus {
    PENDING,
    SUCCEEDED,
    FAILED,
    UNKNOWN,
    MANUAL_REVIEW
}
