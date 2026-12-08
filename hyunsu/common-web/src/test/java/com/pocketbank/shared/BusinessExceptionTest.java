package com.pocketbank.shared;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class BusinessExceptionTest {

    @Test
    void 업무_오류는_5xx_코드로_만들_수_없다() {
        // 5xx 를 업무 오류로 던지면 INFO 로그만 남고 traceId·ERROR 로그 없이 500 이 나간다
        assertThatThrownBy(() -> new BusinessException(ErrorCode.INTERNAL_ERROR))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
