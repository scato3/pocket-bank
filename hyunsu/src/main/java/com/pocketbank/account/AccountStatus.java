package com.pocketbank.account;

// 채널계 응답에도 실려야 해서 domain 이 아니라 모듈 루트(공개 영역)에 둔다
// 상태를 더하면 DB 의 CHECK 제약도 새 마이그레이션으로 바꾼다(V9)
public enum AccountStatus {
    ACTIVE,
    SUSPENDED,
    CLOSED // 행을 지우지 않고 상태만 바꾼다. 원장 줄이 계좌를 참조하고 있어 거래 기록이 남아야 한다
}
