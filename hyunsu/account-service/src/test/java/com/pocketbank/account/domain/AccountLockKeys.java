package com.pocketbank.account.domain;

// 다른 패키지 테스트가 계좌 락 키를 만든다
public final class AccountLockKeys {

    private AccountLockKeys() {}

    public static String of(String accountNumber) {
        return AccountLocks.key(accountNumber);
    }
}
