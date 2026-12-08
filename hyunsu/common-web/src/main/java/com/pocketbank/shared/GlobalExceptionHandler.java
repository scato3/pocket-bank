package com.pocketbank.shared;

import jakarta.validation.ConstraintViolation;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClientException;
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
    @ExceptionHandler(BusinessException.class)
    ResponseEntity<Object> handleBusiness(BusinessException e) {
        log.info("business error code={}", e.errorCode());
        return failure(e.errorCode());
    }

    // lock_timeout(55P03)과 데드락(40P01)이 같은 예외 클래스로 와서 SQLState 로 구분해 남긴다
    // 혼잡이라 WARN 이다. 예외 메시지에는 SQL 이 있어 응답·로그에 싣지 않는다
    @ExceptionHandler(PessimisticLockingFailureException.class)
    ResponseEntity<Object> handleLockConflict(PessimisticLockingFailureException e) {
        String sqlState = e.getMostSpecificCause() instanceof SQLException sql ? sql.getSQLState() : null;
        log.warn("lock conflict: {} sqlState={}", e.getClass().getSimpleName(), sqlState);
        return failure(ErrorCode.CONCURRENT_TRANSACTION);
    }

    // Spring 이 타입으로 알려 주는 DB 시간 초과만 503 으로 답한다. 커밋 flush·커넥션 풀 대기 초과는 전용 타입이 없어
    // 500 + Sentry 로 둔다. 예외 문구로 가려내지 않는다
    @ExceptionHandler({QueryTimeoutException.class, TransactionTimedOutException.class})
    ResponseEntity<Object> handleDbTimeout(Exception e) {
        log.warn("db timeout: {}", e.getClass().getSimpleName());
        return failure(ErrorCode.SERVICE_BUSY);
    }

    // 다른 우리 서비스가 답하지 않았다(타임아웃·끊김·5xx). 처리됐는지 모르지만 돈이 움직이는 요청은 멱등키가 있어 다시 보내도 된다
    // 받는 쪽 5xx 는 그 서비스가 이미 Sentry 로 보냈다. 끊김·시간 초과·읽지 못한 응답은 받는 쪽에 기록이 없어 여기서 보낸다
    // 예외 메시지에는 주소(계좌번호)가 있어 로그에는 클래스 이름만 남긴다. Sentry 쪽은 SentryEventScrubber 가 메시지를 지운다
    @ExceptionHandler(RestClientException.class)
    ResponseEntity<Object> handleServiceUnavailable(RestClientException e) {
        log.warn("downstream service failed: {}", e.getClass().getSimpleName());
        if (!(e instanceof HttpServerErrorException)) {
            errorReporter.reportHttpUnexpected(e, MDC.get(TraceIdFilter.MDC_KEY));
        }
        return failure(ErrorCode.SERVICE_BUSY);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> handleUnexpected(Exception e) {
        return unexpected(e, ErrorCode.INTERNAL_ERROR.status(), new HttpHeaders());
    }

    // 요청 검증 위반은 제약의 message 에 단 코드로 답한다. 매개변수 제약이 있는 메서드면 아래 메서드 검증 예외로 온다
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
    private static ResponseEntity<Object> validationFailure(
            HttpStatusCode status, HttpHeaders headers, List<ErrorCode> codes, List<String> violations) {
        Set<ErrorCode> distinct = Set.copyOf(codes);
        ErrorCode code = distinct.size() == 1 ? distinct.iterator().next() : ErrorCode.INVALID_REQUEST;
        log.info("validation rejected code={} violations={}", code, violations);
        return json(status, headers, ApiResponse.failure(code));
    }

    // 예: toAccountNumber:ValidAccountNumber
    private static String describe(ObjectError error) {
        String target = error instanceof FieldError fieldError ? fieldError.getField() : error.getObjectName();
        return target + ":" + constraintName(error.unwrap(ConstraintViolation.class));
    }

    private static String constraintName(ConstraintViolation<?> violation) {
        return violation
                .getConstraintDescriptor()
                .getAnnotation()
                .annotationType()
                .getSimpleName();
    }

    // 본문 타입 오류는 HttpMessageNotReadableException 으로 따로 온다. @ModelAttribute 를 쓰면 바인딩 오류가 섞여 unwrap 이 실패한다
    private static ErrorCode codeOf(ObjectError error) {
        return codeOf(error.unwrap(ConstraintViolation.class));
    }

    // 제약 message 에 단 ErrorCode 이름(예: @ValidAccountNumber 의 INVALID_ACCOUNT_NUMBER)을 코드로 쓴다. 아니면 형식 오류다
    private static ErrorCode codeOf(ConstraintViolation<?> violation) {
        String name = violation.getMessageTemplate();
        return Arrays.stream(ErrorCode.values())
                .filter(code -> code.name().equals(name))
                .findFirst()
                .orElse(ErrorCode.INVALID_REQUEST);
    }

    // Spring 기본 예외의 상태 코드·헤더는 그대로 쓰고 본문만 바꾼다
    // Spring 이 만든 본문(ProblemDetail)은 버린다. detail·instance 에 요청 경로(계좌번호)가 실린다
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception ex, Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
        ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, statusCode, request);
        if (response == null) { // 응답이 이미 나갔다
            return null;
        }
        if (statusCode.is5xxServerError()) {
            return unexpected(ex, statusCode, headers);
        }
        // 예외 메시지는 입력값을 담을 수 있어 클래스 이름만 남긴다
        log.info(
                "request rejected status={} exception={}",
                statusCode.value(),
                ex.getClass().getSimpleName());
        return json(statusCode, headers, ApiResponse.failure(codeOfStatus(statusCode)));
    }

    private static ErrorCode codeOfStatus(HttpStatusCode statusCode) {
        return switch (statusCode.value()) {
            case 404 -> ErrorCode.NOT_FOUND;
            case 405 -> ErrorCode.METHOD_NOT_ALLOWED;
            default -> ErrorCode.INVALID_REQUEST;
        };
    }

    // 응답에는 고정 문구만 싣는다. 예외 메시지에 SQL·내부 값이 들어 있을 수 있다
    private ResponseEntity<Object> unexpected(Exception e, HttpStatusCode statusCode, HttpHeaders headers) {
        String traceId = MDC.get(TraceIdFilter.MDC_KEY);
        log.error("unexpected error traceId={}", traceId, e);
        errorReporter.reportHttpUnexpected(e, traceId);
        return json(statusCode, headers, ApiResponse.failure(ErrorCode.INTERNAL_ERROR, Map.of("traceId", traceId)));
    }

    // 함정: Content-Type 을 정하지 않으면 Accept: text/plain 요청에서 이 처리기가 실패해 원래 예외가 밖으로 나간다
    private static ResponseEntity<Object> json(HttpStatusCode statusCode, HttpHeaders headers, Object body) {
        return ResponseEntity.status(statusCode)
                .headers(headers)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static ResponseEntity<Object> failure(ErrorCode code) {
        return json(code.status(), new HttpHeaders(), ApiResponse.failure(code));
    }
}
