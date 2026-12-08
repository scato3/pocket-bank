package com.pocketbank.channel.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.channel.api.AccountController.AccountResponse;
import com.pocketbank.channel.api.AccountController.InterbankTransferResponse;
import com.pocketbank.channel.api.AccountController.TransactionsResponse;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

// 공개 API 의 enum 값. 상수를 더하거나 지우면 클라이언트 계약이 바뀐다. 이 목록을 함께 고쳐야 통과한다
class ApiValuesTest {

    @Test
    void API_값은_약속한_것만_있다() {
        assertThat(Arrays.stream(AccountResponse.Status.values()).map(Enum::name))
                .containsExactly("ACTIVE", "SUSPENDED", "CLOSED");
        assertThat(Arrays.stream(InterbankTransferResponse.Status.values()).map(Enum::name))
                .containsExactly("REQUESTED", "PENDING", "SUCCEEDED", "FAILED", "UNKNOWN", "MANUAL_REVIEW");
        assertThat(Arrays.stream(TransactionsResponse.Type.values()).map(Enum::name))
                .containsExactly(
                        "DEPOSIT",
                        "WITHDRAWAL",
                        "TRANSFER_IN",
                        "TRANSFER_OUT",
                        "DEPOSIT_CANCELED",
                        "WITHDRAWAL_CANCELED",
                        "TRANSFER_IN_CANCELED",
                        "TRANSFER_OUT_CANCELED",
                        "INTERBANK_TRANSFER_OUT");
    }
}
