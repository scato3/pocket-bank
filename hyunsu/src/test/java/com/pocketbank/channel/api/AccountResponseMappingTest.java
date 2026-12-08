package com.pocketbank.channel.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.account.AccountStatus;
import com.pocketbank.account.TransactionPage;
import com.pocketbank.channel.api.AccountController.AccountResponse;
import com.pocketbank.channel.api.AccountController.InterbankTransferResponse;
import com.pocketbank.channel.api.AccountController.TransactionsResponse;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;

// 상태·거래 종류의 JSON 값을 직렬화까지 해서 고정한다
// name() 만 비교하면 누가 @JsonValue 를 붙여 JSON 값이 바뀌어도 통과한다
class AccountResponseMappingTest {

    private final JsonMapper json = new JsonMapper();

    @ParameterizedTest
    @CsvSource({"ACTIVE, ACTIVE", "SUSPENDED, SUSPENDED", "CLOSED, CLOSED"})
    void 계좌_상태를_API_값으로_옮긴다(AccountStatus status, String expected) {
        assertThat(json.writeValueAsString(AccountResponse.Status.from(status))).isEqualTo('"' + expected + '"');
    }

    @ParameterizedTest
    @CsvSource({
        "DEPOSIT, DEPOSIT",
        "WITHDRAWAL, WITHDRAWAL",
        "TRANSFER_IN, TRANSFER_IN",
        "TRANSFER_OUT, TRANSFER_OUT",
        "DEPOSIT_CANCELED, DEPOSIT_CANCELED",
        "WITHDRAWAL_CANCELED, WITHDRAWAL_CANCELED",
        "TRANSFER_IN_CANCELED, TRANSFER_IN_CANCELED",
        "TRANSFER_OUT_CANCELED, TRANSFER_OUT_CANCELED",
        "INTERBANK_TRANSFER_OUT, INTERBANK_TRANSFER_OUT"
    })
    void 거래_종류를_API_값으로_옮긴다(TransactionPage.Type type, String expected) {
        assertThat(json.writeValueAsString(TransactionsResponse.Type.from(type)))
                .isEqualTo('"' + expected + '"');
    }

    @Test
    void API_값은_약속한_것만_있다() {
        // API 쪽에 상수를 더하거나 지우면 클라이언트 계약이 바뀐다. 이 목록을 함께 고쳐야 통과한다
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
