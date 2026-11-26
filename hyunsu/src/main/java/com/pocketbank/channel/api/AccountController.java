package com.pocketbank.channel.api;

import com.pocketbank.account.AccountApi;
import com.pocketbank.account.AccountResult;
import com.pocketbank.account.AccountStatus;
import com.pocketbank.shared.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/accounts")
class AccountController {

    private static final Logger log = LoggerFactory.getLogger(AccountController.class);

    private final AccountApi accountApi;

    AccountController(AccountApi accountApi) {
        this.accountApi = accountApi;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    ApiResponse<AccountResponse> open(@Valid @RequestBody OpenAccountRequest request) {
        return ApiResponse.success(AccountResponse.from(accountApi.open(request.ownerName())));
    }

    // 멱등키가 없어 같은 요청을 다시 보내면 두 번 입금된다. 레슨 9 에서 막는다
    @PostMapping("/{accountNumber}/deposits")
    ApiResponse<AccountResponse> deposit(
            @PathVariable String accountNumber, @Valid @RequestBody DepositRequest request) {
        return ApiResponse.success(AccountResponse.from(accountApi.deposit(accountNumber, request.amount())));
    }

    // 계정계 엔티티가 거부한 금액(소수·최댓값 초과)을 500 대신 400 으로 돌려준다
    // 임시 처리(레슨 4 ①-d2 에서 금액을 업무 오류로 바꾸고 ①-d3 에서 지운다). 한계: 코드 버그로 나는 IllegalArgumentException
    // (예: 시퀀스 상한과 MAX_SEQUENCE 불일치)도 400 으로 보인다. 그래서 응답과 별개로 로그를 남긴다
    // 예외 메시지에는 입력값이 들어가지 않는다. 응답에는 고정 문구만 쓴다
    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail handleInvalidInput(IllegalArgumentException e) {
        log.warn("account request rejected: {}", e.getMessage());
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Invalid account request.");
    }

    record OpenAccountRequest(@NotBlank @Size(max = 50) String ownerName) {}

    // 소수·최댓값은 계정계 엔티티 규칙이 거부한다(위 처리기가 400 으로). 여기서 같은 규칙을 다시 쓰지 않는다
    record DepositRequest(@NotNull @Positive BigDecimal amount) {}

    // 계정계 결과를 그대로 내보내지 않고 API 전용 형식으로 옮긴다. 계정계 결과가 바뀌어도 API 응답은 따로 관리한다
    record AccountResponse(
            String accountNumber, String ownerName, BigDecimal balance, AccountStatus status, Instant openedAt) {

        static AccountResponse from(AccountResult result) {
            return new AccountResponse(
                    result.accountNumber(), result.ownerName(), result.balance(), result.status(), result.openedAt());
        }
    }
}
