package com.pocketbank;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.springframework.dao.DataIntegrityViolationException;

// DB 제약이 거부했는지는 예외 종류와 제약 이름으로 본다. 유니크 위반은 하위 타입(DuplicateKeyException)이라 따로 단언한다
public final class DbConstraintAssertions {

    private DbConstraintAssertions() {}

    public static void assertViolates(String constraint, ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining(constraint);
    }
}
