package com.pocketbank.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class BusinessExceptionTest {

    @Test
    void 업무_오류는_5xx_코드로_만들_수_없다() {
        // 5xx 를 업무 오류로 던지면 INFO 로그만 남고 traceId·ERROR 로그 없이 500 이 나간다
        assertThatThrownBy(() -> new BusinessException(ErrorCode.INTERNAL_ERROR))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 사유를_주지_않으면_UNSPECIFIED다() {
        assertThat(new BusinessException(ErrorCode.INSUFFICIENT_BALANCE).reason())
                .isEqualTo(RejectReason.UNSPECIFIED);
    }

    @Test
    void 사유로_만들면_코드는_사유가_정한다() {
        BusinessException e = new BusinessException(RejectReason.AMOUNT_HAS_FRACTION);

        assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_AMOUNT);
        assertThat(e.reason()).isEqualTo(RejectReason.AMOUNT_HAS_FRACTION);
    }

    @Test
    void 사유_생성자에는_UNSPECIFIED나_null을_넣을_수_없다() {
        assertThatThrownBy(() -> new BusinessException(RejectReason.UNSPECIFIED))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BusinessException((RejectReason) null)).isInstanceOf(NullPointerException.class);
    }

    // 사유마다 정한 코드가 4xx 인지(5xx 면 생성자가 거부한다) 사유를 추가할 때마다 확인한다
    @ParameterizedTest
    @EnumSource(value = RejectReason.class, mode = EnumSource.Mode.EXCLUDE, names = "UNSPECIFIED")
    void 모든_사유는_업무_오류를_만들_수_있다(RejectReason reason) {
        assertThat(new BusinessException(reason).errorCode()).isEqualTo(reason.errorCode());
    }
}
