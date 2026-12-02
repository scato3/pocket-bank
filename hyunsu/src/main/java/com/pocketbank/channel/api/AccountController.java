package com.pocketbank.channel.api;

import com.pocketbank.account.AccountApi;
import com.pocketbank.account.AccountResult;
import com.pocketbank.account.AccountStatus;
import com.pocketbank.account.IdempotencyKey;
import com.pocketbank.account.TransactionPage;
import com.pocketbank.account.TransactionResult;
import com.pocketbank.shared.ApiResponse;
import com.pocketbank.shared.ValidationCode.InvalidAccountNumber;
import com.pocketbank.shared.ValidationCode.InvalidAmount;
import com.pocketbank.shared.ValidationCode.InvalidOwnerName;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/accounts")
class AccountController {

    // 돈이 움직이는 요청(입금·출금·이체·취소)의 멱등키 헤더(레슨 9). 없거나 형식이 틀리면 400 INVALID_REQUEST 다
    // 영문·숫자·하이픈·밑줄 1~255자(UUID 가 들어간다). 255 는 저장 컬럼(V13) 길이다
    // IETF 초안은 따옴표로 감싼 문자열("uuid")을 쓰지만 따옴표 없는 값만 받는다(Stripe 등 실무 API 와 같다). 따옴표를 보내면 400
    static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    static final String IDEMPOTENCY_KEY_FORMAT = "[A-Za-z0-9_-]{1,255}";

    private final AccountApi accountApi;
    private final CursorCodec cursorCodec;

    AccountController(AccountApi accountApi, CursorCodec cursorCodec) {
        this.accountApi = accountApi;
        this.cursorCodec = cursorCodec;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    ApiResponse<AccountResponse> open(@Valid @RequestBody OpenAccountRequest request) {
        return ApiResponse.success(AccountResponse.from(accountApi.open(request.ownerName())));
    }

    @PostMapping("/{accountNumber}/deposits")
    ApiResponse<TransactionResponse> deposit(
            @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
            @Valid @RequestBody DepositRequest request) {
        return ApiResponse.success(TransactionResponse.from(
                accountApi.deposit(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
    }

    // 인증이 없어 계좌번호만 알면 누구나 출금한다(레슨 22)
    @PostMapping("/{accountNumber}/withdrawals")
    ApiResponse<TransactionResponse> withdraw(
            @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
            @Valid @RequestBody WithdrawalRequest request) {
        return ApiResponse.success(TransactionResponse.from(
                accountApi.withdraw(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
    }

    // 응답은 보내는 계좌의 결과다. 받는 사람의 이름·잔액은 보내는 사람에게 보여 줄 정보가 아니다
    // 인증이 없어 계좌번호만 알면 남의 돈을 옮길 수 있다(레슨 22)
    @PostMapping("/{accountNumber}/transfers")
    ApiResponse<TransactionResponse> transfer(
            @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
            @Valid @RequestBody TransferRequest request) {
        return ApiResponse.success(TransactionResponse.from(accountApi.transfer(
                new IdempotencyKey(idempotencyKey), accountNumber, request.toAccountNumber(), request.amount())));
    }

    // 상태 변경은 동작마다 경로를 둔다. 전이마다 규칙이 달라(해지는 잔액 0원) PATCH {status} 로 값만 바꾸는 모양이 맞지 않고,
    // DELETE /accounts/{no} 는 계좌 행을 지우는 것으로 읽히는데 해지는 원장을 남긴다
    // 인증이 없어 계좌번호만 알면 누구나 정지·해지한다. 실제로는 정지는 은행 직원·사고 신고, 해지는 본인 인증 뒤에 한다(레슨 22)
    @PostMapping("/{accountNumber}/suspend")
    ApiResponse<AccountResponse> suspend(
            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber) {
        return ApiResponse.success(AccountResponse.from(accountApi.suspend(accountNumber)));
    }

    @PostMapping("/{accountNumber}/reactivate")
    ApiResponse<AccountResponse> reactivate(
            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber) {
        return ApiResponse.success(AccountResponse.from(accountApi.reactivate(accountNumber)));
    }

    @PostMapping("/{accountNumber}/close")
    ApiResponse<AccountResponse> close(
            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber) {
        return ApiResponse.success(AccountResponse.from(accountApi.close(accountNumber)));
    }

    // 거래 취소. 거래번호는 내역 응답의 transactionId 다. UUID 로 받아 형식이 틀리면 400 INVALID_REQUEST 가 된다
    // 응답은 요청한 계좌의 결과다(이체 취소에서 상대 계좌의 잔액은 보여 주지 않는다)
    // 같은 멱등키로 다시 보내면 첫 결과를 받는다. 다른 키로 같은 거래를 다시 취소하면 TRANSACTION_ALREADY_CANCELED 다
    // 인증이 없어 계좌번호와 거래번호만 알면 누구나 취소한다(레슨 22)
    @PostMapping("/{accountNumber}/transactions/{transactionId}/cancel")
    ApiResponse<TransactionResponse> cancel(
            @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
            @PathVariable UUID transactionId) {
        return ApiResponse.success(TransactionResponse.from(
                accountApi.cancel(new IdempotencyKey(idempotencyKey), accountNumber, transactionId)));
    }

    // 커서가 없으면 최근 거래부터. 다음 쪽은 응답의 nextCursor 를 그대로 보낸다
    // size 를 여기서 거르지 않으면 계정계 검사(IllegalArgumentException)가 500 으로 나간다(재현 기록: 07-transaction-history-3b.md)
    // 인증이 없어 계좌번호만 알면 누구나 내역을 본다(레슨 22)
    @GetMapping("/{accountNumber}/transactions")
    ApiResponse<TransactionsResponse> transactions(
            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") @Min(1) @Max(TransactionPage.MAX_SIZE) int size) {
        Long lineId = cursor == null ? null : cursorCodec.decode(accountNumber, cursor);
        TransactionPage page = accountApi.transactions(accountNumber, lineId, size);
        String nextCursor = page.nextCursor() == null ? null : cursorCodec.encode(accountNumber, page.nextCursor());
        return ApiResponse.success(TransactionsResponse.from(page, nextCursor));
    }

    // 이름이 없으면 형식 오류, 비었거나 길면 엔티티의 숨은 문자 거부와 같은 INVALID_OWNER_NAME 이다(ValidationCode)
    // @NotNull 은 @NotBlank 와 겹쳐 보여도 지우지 않는다. 빠진 값이 둘을 함께 위반해야 형식 오류(INVALID_REQUEST)가 된다
    record OpenAccountRequest(
            @NotNull @NotBlank(payload = InvalidOwnerName.class) @Size(max = 50, payload = InvalidOwnerName.class)
            String ownerName) {}

    // 아래 요청 모두 소수·최댓값은 계정계 엔티티 규칙이 거부한다(INVALID_AMOUNT). 여기서 같은 규칙을 다시 쓰지 않는다
    // 0 이하는 여기서 거부하지만 코드는 엔티티와 같은 INVALID_AMOUNT 다(ValidationCode)
    // 입금·출금은 모양이 같아도 따로 둔다. 한쪽에 필드를 더할 때 다른 API 계약이 함께 바뀌지 않는다
    record DepositRequest(
            @NotNull @Positive(payload = InvalidAmount.class)
            BigDecimal amount) {}

    record WithdrawalRequest(
            @NotNull @Positive(payload = InvalidAmount.class)
            BigDecimal amount) {}

    record TransferRequest(
            @NotNull @ValidAccountNumber(payload = InvalidAccountNumber.class)
            String toAccountNumber,

            @NotNull @Positive(payload = InvalidAmount.class)
            BigDecimal amount) {}

    // 계정계 결과를 그대로 내보내지 않고 API 전용 형식으로 옮긴다. 계정계 결과가 바뀌어도 API 응답은 따로 관리한다
    // enum 도 API 전용을 둔다. 계정계 enum 을 그대로 실으면 계정계에서 상수 이름을 바꿀 때 JSON 값이 함께 바뀐다
    // 매핑은 default 없는 switch 식이라 계정계에 값이 늘면 여기서 컴파일 오류가 난다(API 값을 정하라는 신호)
    record AccountResponse(
            String accountNumber, String ownerName, BigDecimal balance, Status status, Instant openedAt) {

        static AccountResponse from(AccountResult result) {
            return new AccountResponse(
                    result.accountNumber(),
                    result.ownerName(),
                    result.balance(),
                    Status.from(result.status()),
                    result.openedAt());
        }

        enum Status {
            ACTIVE,
            SUSPENDED,
            CLOSED;

            static Status from(AccountStatus status) {
                return switch (status) {
                    case ACTIVE -> ACTIVE;
                    case SUSPENDED -> SUSPENDED;
                    case CLOSED -> CLOSED;
                };
            }
        }
    }

    // 돈이 움직인 거래의 응답. 이번 거래번호로 내역을 다시 조회하지 않고도 거래를 확인·취소할 수 있다
    // originalTransactionId 는 취소일 때만 있다(취소한 원거래). 거래번호가 생기기 전에 처리된 요청을 같은 멱등키로 다시 보내면
    // transactionId·postedAt 이 null 이다
    record TransactionResponse(
            UUID transactionId, UUID originalTransactionId, Instant postedAt, AccountResponse account) {

        static TransactionResponse from(TransactionResult result) {
            return new TransactionResponse(
                    result.transactionId(),
                    result.originalTransactionId(),
                    result.postedAt(),
                    AccountResponse.from(result.account()));
        }
    }

    record TransactionsResponse(List<Item> items, String nextCursor) {

        static TransactionsResponse from(TransactionPage page, String nextCursor) {
            return new TransactionsResponse(
                    page.items().stream()
                            .map(item -> new Item(
                                    item.transactionNumber(), Type.from(item.type()), item.amount(), item.postedAt()))
                            .toList(),
                    nextCursor);
        }

        // 거래번호는 transactionId 로 내보낸다(레슨 8a ⑤ 사용자 결정, 취소 API 의 경로 변수). 커서(nextCursor)와 달리 거래마다 고정된 값이다
        record Item(UUID transactionId, Type type, BigDecimal amount, Instant postedAt) {}

        enum Type {
            DEPOSIT,
            WITHDRAWAL,
            TRANSFER_IN,
            TRANSFER_OUT,
            DEPOSIT_CANCELED,
            WITHDRAWAL_CANCELED,
            TRANSFER_IN_CANCELED,
            TRANSFER_OUT_CANCELED;

            static Type from(TransactionPage.Type type) {
                return switch (type) {
                    case DEPOSIT -> DEPOSIT;
                    case WITHDRAWAL -> WITHDRAWAL;
                    case TRANSFER_IN -> TRANSFER_IN;
                    case TRANSFER_OUT -> TRANSFER_OUT;
                    case DEPOSIT_CANCELED -> DEPOSIT_CANCELED;
                    case WITHDRAWAL_CANCELED -> WITHDRAWAL_CANCELED;
                    case TRANSFER_IN_CANCELED -> TRANSFER_IN_CANCELED;
                    case TRANSFER_OUT_CANCELED -> TRANSFER_OUT_CANCELED;
                };
            }
        }
    }
}
