package com.pocketbank;

import java.util.UUID;

// 주인 확인이 관심사가 아닌 테스트가 계좌를 열고 거래할 때 쓰는 고객
public final class TestCustomers {

    public static final UUID CUSTOMER = UUID.fromString("00000000-0000-0000-0000-00000000c0de");

    private TestCustomers() {}
}
