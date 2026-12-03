package com.pocketbank.shared;

import jakarta.validation.ConstraintViolation;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final ErrorReporter errorReporter;

    GlobalExceptionHandler(ErrorReporter errorReporter) {
        this.errorReporter = errorReporter;
    }

    // 예상한 실패라 INFO 로만 남긴다. ERROR 로 남기면 잔액 부족 같은 정상 거절이 장애 알림을 뒤덮는다
    // 없으면 아래 Exception 처리기로 떨어져 500 이 된다(테스트로 확인)
    @ExceptionHandler(BusinessException.class)
    ResponseEntity<Object> handleBusiness(BusinessException e) {
        log.info("business error code={}", e.errorCode());
        return failure(e.errorCode());
    }

    // 락 대기 상한(lock_timeout, 55P03)을 넘기면 CannotAcquireLockException 이 온다(AccountConcurrencyTest 가 확인)
    // 데드락(40P01)도 같은 예외로 온다(확인: 레슨 6 ② 재현, docs/changes/06-transfer-2.md). 클래스 이름이 같아 SQLState 로 둘을 구분한다
    // 서버 버그가 아니라 혼잡이라 ERROR 대신 WARN 이다. 예외 메시지에는 SQL 이 있어 응답·로그에 싣지 않는다
    @ExceptionHandler(PessimisticLockingFailureException.class)
    ResponseEntity<Object> handleLockConflict(PessimisticLockingFailureException e) {
        String sqlState = e.getMostSpecificCause() instanceof SQLException sql ? sql.getSQLState() : null;
        log.warn("lock conflict: {} sqlState={}", e.getClass().getSimpleName(), sqlState);
        return failure(ErrorCode.CONCURRENT_TRANSACTION);
    }

    // Spring 이 타입으로 알려 주는 DB 시간 초과만 503 으로 답한다(DbTimeoutTest 가 확인)
    //   문장 상한(statement_timeout)이나 마감까지 남은 시간으로 끊긴 문장: QueryTimeoutException(57014)
    //   마감이 지난 뒤 Spring 이 거는 문장(JdbcClient, 저장소 쿼리): TransactionTimedOutException
    // 마감이 지난 뒤 Hibernate 가 직접 보내는 문장(커밋 flush)과 커넥션 풀 대기 초과는 전용 타입이 없어 500 + Sentry 로 둔다.
    // 라이브러리의 예외 문구나 내부 구현으로 가려내지 않는다
    @ExceptionHandler({QueryTimeoutException.class, TransactionTimedOutException.class})
    ResponseEntity<Object> handleDbTimeout(Exception e) {
        log.warn("db timeout: {}", e.getClass().getSimpleName());
        return failure(ErrorCode.SERVICE_BUSY);
    }

    // 처리기가 없으면 예외가 서블릿 밖으로 나가 Spring Boot 기본 오류 응답이 된다
    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> handleUnexpected(Exception e) {
        return unexpected(e, ErrorCode.INTERNAL_ERROR.status(), new HttpHeaders());
    }

    // 요청 검증 위반은 위반한 제약의 message 에 단 코드로 답한다(codeOf). 본문(@Valid)이면 첫 번째, 매개변수 제약(@Pattern 등)이
    // 있는 메서드면 두 번째 예외로 온다(Spring 이 메서드 검증으로 바꾼다)
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<ErrorCode> codes = ex.getBindingResult().getAllErrors().stream()
                .map(GlobalExceptionHandler::codeOf)
                .toList();
        List<String> violations = ex.getBindingResult().getAllErrors().stream()
                .map(GlobalExceptionHandler::describe)
                .toList();
        return validationFailure(status, headers, codes, violations);
    }

    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(
            HandlerMethodValidationException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        // 반환값 검증 실패는 Spring 이 500 으로 정한다(서버 버그). 요청 오류 코드로 덮지 않고 예상 못 한 오류로 처리한다
        if (status.is5xxServerError()) {
            return unexpected(ex, status, headers);
        }
        List<ErrorCode> codes = new ArrayList<>();
        List<String> violations = new ArrayList<>();
        for (ParameterValidationResult result : ex.getParameterValidationResults()) {
            for (MessageSourceResolvable error : result.getResolvableErrors()) {
                if (error instanceof ObjectError objectError) {
                    codes.add(codeOf(objectError));
                    violations.add(describe(objectError));
                } else {
                    ConstraintViolation<?> violation = result.unwrap(error, ConstraintViolation.class);
                    codes.add(codeOf(violation));
                    violations.add(result.getMethodParameter().getParameterName() + ":" + constraintName(violation));
                }
            }
        }
        return validationFailure(status, headers, codes, violations);
    }

    // 어느 필드가 어떤 제약을 어겼는지만 로그에 남긴다. 거부된 값은 남기지 않는다(개인정보)
    // 위반이 여럿이고 코드가 서로 다르면 INVALID_REQUEST 다(예: 계좌번호 형식과 금액이 함께 틀림)
    private static ResponseEntity<Object> validationFailure(
            HttpStatusCode status, HttpHeaders headers, List<ErrorCode> codes, List<String> violations) {
        Set<ErrorCode> distinct = Set.copyOf(codes);
        ErrorCode code = distinct.size() == 1 ? distinct.iterator().next() : ErrorCode.INVALID_REQUEST;
        log.info("validation rejected code={} violations={}", code, violations);
        return json(status, headers, ApiResponse.failure(code));
    }

    // 예: amount:Positive. 제약 위반이 아닌 바인딩 오류는 Spring 이 붙인 오류 코드(typeMismatch 등)를 쓴다
    private static String describe(ObjectError error) {
        String target = error instanceof FieldError fieldError ? fieldError.getField() : error.getObjectName();
        String constraint = error.contains(ConstraintViolation.class)
                ? constraintName(error.unwrap(ConstraintViolation.class))
                : error.getCode();
        return target + ":" + constraint;
    }

    private static String constraintName(ConstraintViolation<?> violation) {
        return violation
                .getConstraintDescriptor()
                .getAnnotation()
                .annotationType()
                .getSimpleName();
    }

    // 바인딩 오류에는 제약 위반이 아닌 것(타입 변환 실패 등)도 있다. 그건 형식 오류다. 제약 위반이 아닌데 꺼내면 예외가 나 500 이 된다
    private static ErrorCode codeOf(ObjectError error) {
        return error.contains(ConstraintViolation.class)
                ? codeOf(error.unwrap(ConstraintViolation.class))
                : ErrorCode.INVALID_REQUEST;
    }

    // 업무 코드가 있는 제약은 message 에 코드 이름을 단다(예: @Positive(message = "INVALID_AMOUNT")). 같은 잘못된 값이면
    // 요청 검증이 거부하든 엔티티가 거부하든 같은 코드다. 코드 이름이 아닌 message(@NotNull 기본값 등)는 형식 오류다
    private static ErrorCode codeOf(ConstraintViolation<?> violation) {
        String name = violation.getMessageTemplate();
        return Arrays.stream(ErrorCode.values())
                .filter(code -> code.name().equals(name))
                .findFirst()
                .orElse(ErrorCode.INVALID_REQUEST);
    }

    // 요청 검증(400)·없는 경로(404)·지원하지 않는 메서드(405) 같은 Spring 기본 예외는 부모 클래스를 거쳐 여기로 온다
    // 상태 코드와 헤더(405 의 Allow 등)는 Spring 이 정한 값을 그대로 쓰고 본문만 바꾼다
    // Spring 이 만든 본문(ProblemDetail)은 버린다. detail·instance 에 요청 경로(계좌번호)가 실린다(테스트로 확인)
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception ex, Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
        ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, statusCode, request);
        if (response == null) { // 응답이 이미 나갔다
            return null;
        }
        // 경로에 없는 @PathVariable, 응답 JSON 변환 실패처럼 Spring 이 5xx 로 정한 것도 서버 버그다
        if (statusCode.is5xxServerError()) {
            return unexpected(ex, statusCode, headers);
        }
        // 형식 오류(JSON 깨짐, 헤더 누락 등)도 왜 거부했는지 남긴다. 예외 메시지는 입력값을 담을 수 있어 클래스 이름만
        log.info(
                "request rejected status={} exception={}",
                statusCode.value(),
                ex.getClass().getSimpleName());
        return json(statusCode, headers, ApiResponse.failure(codeOfStatus(statusCode)));
    }

    // 따로 코드를 정하지 않은 4xx(415·406 등)는 HTTP 상태는 그대로 두고 code 만 INVALID_REQUEST 로 묶는다
    private static ErrorCode codeOfStatus(HttpStatusCode statusCode) {
        return switch (statusCode.value()) {
            case 404 -> ErrorCode.NOT_FOUND;
            case 405 -> ErrorCode.METHOD_NOT_ALLOWED;
            default -> ErrorCode.INVALID_REQUEST;
        };
    }

    // 응답에는 고정 문구만 싣는다. 예외 메시지에 SQL·내부 값이 들어 있을 수 있다
    // traceId 는 보통 요청 필터(TraceIdFilter)가 만든 값이라 응답 헤더와 같다. MDC 에 없을 때만(필터를 거치지 않은 호출) 새로 만들고,
    // 그때는 헤더와 다르다
    private ResponseEntity<Object> unexpected(Exception e, HttpStatusCode statusCode, HttpHeaders headers) {
        String traceId = Objects.requireNonNullElseGet(
                MDC.get(TraceIdFilter.MDC_KEY), () -> UUID.randomUUID().toString());
        log.error("unexpected error traceId={}", traceId, e);
        // 예상 못 한 오류만 여기까지 온다. 업무 오류·검증 오류·락 충돌은 위 처리기에서 끝나 보내지 않는다
        errorReporter.reportHttpUnexpected(e, traceId);
        return json(statusCode, headers, ApiResponse.failure(ErrorCode.INTERNAL_ERROR, Map.of("traceId", traceId)));
    }

    // Content-Type 을 정해 두지 않으면 Accept 에 맞춰 고르다가 실패한다
    // (확인: Accept: text/plain 이면 이 처리기가 실패해 원래 예외가 서블릿 밖으로 나갔다)
    private static ResponseEntity<Object> json(HttpStatusCode statusCode, HttpHeaders headers, Object body) {
        return ResponseEntity.status(statusCode)
                .headers(headers)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    // 업무 오류·충돌·시간 초과는 ErrorCode 가 정한 상태로 답한다. 요청 검증과 Spring 기본 예외는 Spring 이 정한 상태를 그대로 쓴다
    private static ResponseEntity<Object> failure(ErrorCode code) {
        return json(code.status(), new HttpHeaders(), ApiResponse.failure(code));
    }
}
