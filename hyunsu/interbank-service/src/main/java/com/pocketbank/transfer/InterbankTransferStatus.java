package com.pocketbank.transfer;

// 타행 송금 상태(전이는 InterbankTransferEntity). REQUESTED 는 보류 전, PENDING·UNKNOWN·MANUAL_REVIEW 는 돈이 보류돼 있다
public enum InterbankTransferStatus {
    REQUESTED,
    PENDING,
    SUCCEEDED,
    FAILED,
    UNKNOWN,
    MANUAL_REVIEW
}
