package com.pocketbank.channel.api;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.metadata.ConstraintDescriptor;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

// 계좌번호 묶은 제약을 Validator 로 직접 본다. HTTP 테스트는 응답 코드만 보여 줘서, 위반이 하나로 보고되는지와
// 그 message 가 오류 코드 이름(→ INVALID_ACCOUNT_NUMBER)인지는 여기서 확인한다
class ValidAccountNumberTest {

    private static final Validator VALIDATOR =
            Validation.buildDefaultValidatorFactory().getValidator();

    private record Target(@ValidAccountNumber String accountNumber) {}

    @ParameterizedTest
    @ValueSource(strings = {"100-0000000001", "1", "3333-01-1234567", "12345678901234567890"})
    void 숫자_덩어리를_하이픈_하나로_이은_20자_이하는_통과한다(String accountNumber) {
        assertThat(VALIDATOR.validate(new Target(accountNumber))).isEmpty();
    }

    @Test
    void null은_이_제약이_거부하지_않는다() {
        // 누락은 쓰는 곳의 @NotNull 이 형식 오류(INVALID_REQUEST)로 거부한다
        assertThat(VALIDATOR.validate(new Target(null))).isEmpty();
    }

    // 빈 값은 길이(@Size)와 모양(@Pattern)을 둘 다 어기고, 21자 숫자는 길이만 어긴다. 어느 쪽이든 위반은 하나다
    @ParameterizedTest
    @ValueSource(strings = {"", " ", "abc", "-", "--", "100--1", "-100", "100-", "100-٠١", "123456789012345678901"})
    void 잘못된_계좌번호는_위반_하나로_보고되고_message가_오류_코드_이름이다(String accountNumber) {
        Set<ConstraintViolation<Target>> violations = VALIDATOR.validate(new Target(accountNumber));

        assertThat(violations).singleElement().satisfies(violation -> {
            ConstraintDescriptor<?> descriptor = violation.getConstraintDescriptor();
            // @ReportAsSingleViolation: 안쪽 @Size·@Pattern 이 아니라 묶은 제약으로 보고된다
            assertThat(descriptor.getAnnotation().annotationType()).isEqualTo(ValidAccountNumber.class);
            assertThat(violation.getMessageTemplate()).isEqualTo("INVALID_ACCOUNT_NUMBER");
        });
    }
}
