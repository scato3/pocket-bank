package com.pocketbank.shared;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Payload;
import java.util.Collection;
import java.util.Set;

// 요청 검증(Bean Validation) 위반을 오류 코드로 옮긴다(레슨 10 사용자 결정: 제약의 payload 에 코드를 단다)
// 같은 잘못된 값이면 요청 검증이 거부하든 엔티티가 거부하든 같은 코드다. 예: 금액 0 은 @Positive, 소수는 엔티티가 거부하지만 둘 다 INVALID_AMOUNT
// payload 가 없는 제약(필수값 @NotNull 등)은 형식 오류 INVALID_REQUEST 다
public final class ValidationCode {

    private ValidationCode() {}

    public interface InvalidAmount extends Payload {}

    public interface InvalidOwnerName extends Payload {}

    public interface InvalidAccountNumber extends Payload {}

    static ErrorCode of(ConstraintViolation<?> violation) {
        Set<Class<? extends Payload>> payload =
                violation.getConstraintDescriptor().getPayload();
        if (payload.contains(InvalidAmount.class)) {
            return ErrorCode.INVALID_AMOUNT;
        }
        if (payload.contains(InvalidOwnerName.class)) {
            return ErrorCode.INVALID_OWNER_NAME;
        }
        if (payload.contains(InvalidAccountNumber.class)) {
            return ErrorCode.INVALID_ACCOUNT_NUMBER;
        }
        return ErrorCode.INVALID_REQUEST;
    }

    // 위반이 여럿이고 코드가 서로 다르면 INVALID_REQUEST 다. 형식 오류(빠진 값)를 먼저 고쳐야 나머지를 판단할 수 있다
    // 예: 예금주 이름이 없으면 @NotNull(INVALID_REQUEST)과 @NotBlank(INVALID_OWNER_NAME)가 함께 위반된다
    static ErrorCode combine(Collection<ErrorCode> codes) {
        Set<ErrorCode> distinct = Set.copyOf(codes);
        return distinct.size() == 1 ? distinct.iterator().next() : ErrorCode.INVALID_REQUEST;
    }
}
