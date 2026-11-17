package com.pocketbank.account.domain;

import java.util.Locale;

// 계좌번호 형식 규칙: 지점코드 "100" + "-" + 10자리 일련번호 (예: 100-0000000007)
// 형식을 이 클래스 한 곳에 모은다. 형식이 바뀌면 여기만 고치면 되고, 서비스·테스트가 각자 문자열을 조립하지 않는다
// final + private 생성자: 객체를 만들 필요가 없는 유틸리티 클래스. 상속하거나 new 로 만드는 실수를 막는다
final class AccountNumber {

    private static final String BRANCH_CODE = "100"; // 학습용 고정 지점 코드
    private static final int SEQUENCE_DIGITS = 10; // 일련번호 자릿수
    // 10자리로 쓸 수 있는 가장 큰 수. V2 시퀀스의 MAXVALUE 와 같은 값이어야 한다 (AccountRepositoryTest 가 둘이 같은지 확인한다)
    static final long MAX_SEQUENCE = 9_999_999_999L;

    private AccountNumber() {}

    // 시퀀스 번호를 계좌번호 문자열로 바꾼다
    static String format(long sequence) {
        // 1 미만이나 10자리를 넘는 번호는 형식을 깨뜨린다 ("100--000000001", "100-10000000000")
        // 시퀀스가 1~MAXVALUE 만 주지만, 다른 곳에서 잘못 부를 수도 있어서 여기서도 막는다
        if (sequence < 1 || sequence > MAX_SEQUENCE) {
            throw new IllegalArgumentException("account sequence out of range: " + sequence);
        }
        // %010d: 10자리 정수, 빈자리는 앞에서부터 0 으로 채운다 (7 → 0000000007)
        // 안 채우면 계좌번호 길이가 제각각이 되어 읽기 어렵고, 문자열 정렬 순서가 숫자 순서와 달라진다
        // Locale.ROOT: 서버 기본 언어와 상관없이 숫자를 0~9 로 쓴다
        // 생략하면 서버 언어가 페르시아어·아랍어일 때 "100-۰۰۰۰۰۰۰۰۰۷" 같은 번호가 저장되어 조회가 안 된다
        return BRANCH_CODE + "-" + String.format(Locale.ROOT, "%0" + SEQUENCE_DIGITS + "d", sequence);
    }
}
