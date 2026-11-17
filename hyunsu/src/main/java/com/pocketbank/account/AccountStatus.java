package com.pocketbank.account;

// 계좌 상태. 계정계 루트 패키지에 두어 다른 모듈(채널계 응답)도 쓸 수 있는 공개 타입으로 만든다
// (domain 하위 패키지에 두면 채널계가 쓰는 순간 ModularityTest 가 실패한다)
public enum AccountStatus {
    ACTIVE // 정상. 정지(SUSPENDED)·해지(CLOSED)는 8번 레슨에서 추가한다 (DB 의 CHECK 제약도 그때 함께 바꾼다)
}
