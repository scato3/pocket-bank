package com.pocketbank.account.domain;

import java.util.Locale;

// 계좌번호 형식: 지점코드 "100" + "-" + 0으로 채운 10자리 일련번호 (예: 100-0000000007)
final class AccountNumber {

    private static final String BRANCH_CODE = "100";
    private static final int SEQUENCE_DIGITS = 10;
    static final long MAX_SEQUENCE = 9_999_999_999L; // V2 시퀀스의 MAXVALUE 와 같아야 한다 (AccountRepositoryTest 가 확인)

    private AccountNumber() {}

    static String format(long sequence) {
        if (sequence < 1 || sequence > MAX_SEQUENCE) {
            throw new IllegalArgumentException("account sequence out of range: " + sequence);
        }
        // Locale.ROOT 가 없으면 서버 언어가 페르시아어일 때 "100-۰۰۰۰۰۰۰۰۰۷" 처럼 다른 숫자 문자가 나온다
        return BRANCH_CODE + "-" + String.format(Locale.ROOT, "%0" + SEQUENCE_DIGITS + "d", sequence);
    }
}
