package com.pocketbank.channel.api;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import jakarta.validation.ReportAsSingleViolation;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

// 계좌번호 입력 검증(경로 변수 8곳과 이체의 받는 계좌번호에 같은 정책, 레슨 10 사용자 결정)
// 숫자 덩어리를 하이픈 하나로 이은 모양, 1~20자. 아니면 DB 를 보기 전에 거부하고, 모양이 맞으면 계정계(DB)가 판단해 없으면 404 다
// 지금 발급 형식(100- + 10자리)은 강제하지 않는다. 발급 규칙은 계정계(domain.AccountNumber)만 관리한다.
// 강제하면 과거 형식·새 형식 계좌가 입구에서 막히고 형식이 늘 때마다 채널계를 고쳐야 한다
// null 은 거부하지 않는다. 누락은 쓰는 곳의 @NotNull 이 형식 오류(INVALID_REQUEST)로 거부한다
//
// 오류 코드는 쓰는 곳에서 단다: @ValidAccountNumber(payload = InvalidAccountNumber.class)
// 함정: 기본값으로 박아 둘 수 없다. 제약의 payload 기본값은 빈 배열이어야 하고(어기면 HV000075 로 모든 요청이 500),
// 안쪽 @Size·@Pattern 은 바깥의 payload 를 물려받는다(확인: ValidAccountNumberTest)
// @ReportAsSingleViolation: 길이와 모양을 함께 어겨도 위반 하나로, 이 제약 이름으로 보고된다
@Size(min = 1, max = ValidAccountNumber.MAX_LENGTH)
@Pattern(regexp = ValidAccountNumber.PATTERN)
@ReportAsSingleViolation
@Constraint(validatedBy = {})
@Target({ElementType.METHOD, ElementType.FIELD, ElementType.PARAMETER, ElementType.ANNOTATION_TYPE})
@Retention(RetentionPolicy.RUNTIME)
@interface ValidAccountNumber {

    // accounts.account_number 컬럼 길이(V1)와 같아야 한다(AccountControllerTest 가 DB 정의와 비교)
    int MAX_LENGTH = 20;

    String PATTERN = "[0-9]+(?:-[0-9]+)*";

    String message() default "invalid account number";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
