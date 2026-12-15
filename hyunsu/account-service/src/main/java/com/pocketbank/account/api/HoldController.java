package com.pocketbank.account.api;

import com.pocketbank.account.AccountApi;
import com.pocketbank.account.HoldResult;
import com.pocketbank.account.HoldStatus;
import com.pocketbank.shared.ApiResponse;
import com.pocketbank.shared.CustomerIdHeader;
import com.pocketbank.shared.ValidAccountNumber;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

// 지급 보류 내부 API. 대외계만 부른다. 모두 보류 번호로 멱등이라, 응답을 못 받은 쪽은 같은 번호로 다시 부르면 된다
// 묶기를 PUT 으로 둔 이유: 부르는 쪽이 번호를 정하고 여러 번 보내도 결과가 같다
@RestController
@RequestMapping("/internal/holds")
class HoldController {

    private final AccountApi accountApi;

    HoldController(AccountApi accountApi) {
        this.accountApi = accountApi;
    }

    @PutMapping("/{holdId}")
    ApiResponse<HoldResponse> place(
            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
            @PathVariable UUID holdId,
            @Valid @RequestBody PlaceHoldRequest request) {
        return ApiResponse.success(
                HoldResponse.from(accountApi.placeHold(customerId, holdId, request.accountNumber(), request.amount())));
    }

    @PostMapping("/{holdId}/settle")
    ApiResponse<HoldResponse> settle(@PathVariable UUID holdId) {
        return ApiResponse.success(HoldResponse.from(accountApi.settleHold(holdId)));
    }

    @PostMapping("/{holdId}/release")
    ApiResponse<HoldResponse> release(@PathVariable UUID holdId) {
        return ApiResponse.success(HoldResponse.from(accountApi.releaseHold(holdId)));
    }

    @PostMapping("/{holdId}/void")
    ApiResponse<HoldResponse> voidHold(@PathVariable UUID holdId) {
        return ApiResponse.success(HoldResponse.from(accountApi.voidHold(holdId)));
    }

    // 오래 묶인 보류 번호(오래된 순 최대 1000개)
    @GetMapping
    ApiResponse<HeldHoldsResponse> held(@RequestParam Instant heldBefore) {
        return ApiResponse.success(new HeldHoldsResponse(accountApi.findHeldBefore(heldBefore)));
    }

    record PlaceHoldRequest(
            @NotNull @ValidAccountNumber String accountNumber,
            @NotNull BigDecimal amount) {}

    record HoldResponse(UUID holdId, Status status, BigDecimal amount) {

        static HoldResponse from(HoldResult result) {
            return new HoldResponse(result.holdId(), Status.from(result.status()), result.amount());
        }

        enum Status {
            HELD,
            SETTLED,
            RELEASED,
            VOIDED;

            static Status from(HoldStatus status) {
                return switch (status) {
                    case HELD -> HELD;
                    case SETTLED -> SETTLED;
                    case RELEASED -> RELEASED;
                    case VOIDED -> VOIDED;
                };
            }
        }
    }

    record HeldHoldsResponse(List<UUID> holdIds) {}
}
