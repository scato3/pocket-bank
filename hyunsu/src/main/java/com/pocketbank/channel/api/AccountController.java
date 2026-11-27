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
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/accounts")
class AccountController {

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

    // 인증이 없어 계좌번호만 알면 누구나 출금한다(레슨 22). 멱등키도 없어 같은 요청을 다시 보내면 두 번 출금된다(레슨 9)
    @PostMapping("/{accountNumber}/withdrawals")
    ApiResponse<AccountResponse> withdraw(
            @PathVariable String accountNumber, @Valid @RequestBody WithdrawalRequest request) {
        return ApiResponse.success(AccountResponse.from(accountApi.withdraw(accountNumber, request.amount())));
    }

    // 응답은 보내는 계좌의 결과다. 받는 사람의 이름·잔액은 보내는 사람에게 보여 줄 정보가 아니다
    // 인증이 없어 계좌번호만 알면 남의 돈을 옮길 수 있고(레슨 22), 멱등키가 없어 다시 보내면 두 번 이체된다(레슨 9)
    @PostMapping("/{accountNumber}/transfers")
    ApiResponse<AccountResponse> transfer(
            @PathVariable String accountNumber, @Valid @RequestBody TransferRequest request) {
        return ApiResponse.success(
                AccountResponse.from(accountApi.transfer(accountNumber, request.toAccountNumber(), request.amount())));
    }

    record OpenAccountRequest(@NotBlank @Size(max = 50) String ownerName) {}

    // 아래 요청 모두 소수·최댓값은 계정계 엔티티 규칙이 거부한다(INVALID_AMOUNT). 여기서 같은 규칙을 다시 쓰지 않는다
    // 입금·출금은 모양이 같아도 따로 둔다. 한쪽에 필드를 더할 때 다른 API 계약이 함께 바뀌지 않는다
    record DepositRequest(@NotNull @Positive BigDecimal amount) {}

    record WithdrawalRequest(@NotNull @Positive BigDecimal amount) {}

    record TransferRequest(
            @NotBlank String toAccountNumber,
            @NotNull @Positive BigDecimal amount) {}

    // 계정계 결과를 그대로 내보내지 않고 API 전용 형식으로 옮긴다. 계정계 결과가 바뀌어도 API 응답은 따로 관리한다
    record AccountResponse(
            String accountNumber, String ownerName, BigDecimal balance, AccountStatus status, Instant openedAt) {

        static AccountResponse from(AccountResult result) {
            return new AccountResponse(
                    result.accountNumber(), result.ownerName(), result.balance(), result.status(), result.openedAt());
        }
    }
}
