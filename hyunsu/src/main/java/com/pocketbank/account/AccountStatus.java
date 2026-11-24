package com.pocketbank.account;

// 채널계 응답에도 실려야 해서 domain 이 아니라 모듈 루트(공개 영역)에 둔다
public enum AccountStatus {
    ACTIVE // 정지·해지는 8번 레슨에서 추가한다. 그때 DB 의 CHECK 제약도 새 마이그레이션으로 바꾼다
}
