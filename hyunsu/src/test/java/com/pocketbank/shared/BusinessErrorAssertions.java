package com.pocketbank.shared;

import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;

// 업무 오류는 예외 종류가 아니라 ErrorCode 로 구분한다. 클라이언트도 이 코드로 분기한다
public final class BusinessErrorAssertions {

    private BusinessErrorAssertions() {}

    public static void assertRejected(ThrowingCallable call, ErrorCode expected) {
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(call)
                .extracting(BusinessException::errorCode)
                .isEqualTo(expected);
    }
}
