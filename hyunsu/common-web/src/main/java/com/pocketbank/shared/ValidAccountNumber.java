package com.pocketbank.shared;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import jakarta.validation.ReportAsSingleViolation;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

// 계좌번호 입력 검증(채널계·내부 API 공통). 숫자 덩어리를 하이픈으로 이은 모양, 1~20자. 발급 형식은 강제하지 않는다(계정계가 관리)
// null 은 거부하지 않는다. 누락은 쓰는 곳의 @NotNull 이 거부한다
@Size(min = 1, max = ValidAccountNumber.MAX_LENGTH)
@Pattern(regexp = ValidAccountNumber.PATTERN)
@ReportAsSingleViolation
@Constraint(validatedBy = {})
@Target({ElementType.METHOD, ElementType.FIELD, ElementType.PARAMETER, ElementType.ANNOTATION_TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface ValidAccountNumber {

    // accounts.account_number 컬럼 길이와 같아야 한다
    int MAX_LENGTH = 20;

    String PATTERN = "[0-9]+(?:-[0-9]+)*";

    String message() default "INVALID_ACCOUNT_NUMBER";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
