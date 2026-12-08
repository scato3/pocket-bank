package com.pocketbank.transfer;

import static com.pocketbank.TestIdempotencyKeys.newKey;
import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.pocketbank.TestAccounts;
import com.pocketbank.account.AccountApi;
import com.pocketbank.account.IdempotencyKey;
import com.pocketbank.account.domain.AccountDomainTestConfig;
import com.pocketbank.external.ExternalBankApi;
import com.pocketbank.external.InquiryOutcome;
import com.pocketbank.external.TransferOutcome;
import com.pocketbank.shared.ErrorCode;
import com.pocketbank.shared.ErrorReporter;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

// 타행 송금 흐름: 송금 건 선점 → 계정계 보류 → 상대 은행 호출(트랜잭션 밖) → 확정·해제 → 송금 건 닫기, 그리고 복구(resolve)
// 실제로 커밋되는 흐름을 보려고 테스트 트랜잭션을 끈다. 만든 계좌는 직접 지운다(보류·송금 건 포함)
@DataJpaTest
@Import({AccountDomainTestConfig.class, InterbankTransferFlow.class, InterbankTransferStore.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class InterbankTransferFlowTest {

    @Autowired
    InterbankTransferFlow flow;

    @Autowired
    InterbankTransferStore store;

    @MockitoSpyBean
    AccountApi accountApi;

    @Autowired
    JdbcClient jdbcClient;

    @MockitoBean
    ExternalBankApi externalBankApi;

    @MockitoBean
    ErrorReporter errorReporter;

    final List<String> committedAccounts = new ArrayList<>();

    @AfterEach
    void 커밋된_계좌_지우기() {
        TestAccounts.deleteAll(committedAccounts);
    }

    @Test
    void 상대_은행을_기다리는_동안_DB_트랜잭션을_쥐지_않고_완료면_보류를_확정한다() {
        String account = openWith("1000");
        AtomicBoolean transactionDuringCall = new AtomicBoolean(true);
        when(externalBankApi.send(any())).thenAnswer(call -> {
            transactionDuringCall.set(TransactionSynchronizationManager.isActualTransactionActive());
            return TransferOutcome.COMPLETED;
        });

        InterbankTransferResult result = transfer(newKey(), account, "700");

        assertThat(transactionDuringCall).isFalse();
        assertThat(result.status()).isEqualTo(InterbankTransferStatus.SUCCEEDED);
        assertThat(result.amount()).isEqualByComparingTo("700");
        assertThat(balance(account)).isEqualTo("300");
        assertThat(held(account)).isEqualTo("0");
    }

    @Test
    void 보류가_거절되면_업무_오류를_그대로_주고_같은_키로_다시_처리할_수_있다() {
        String account = openWith("500");
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.COMPLETED);
        IdempotencyKey key = newKey();

        assertRejected(() -> transfer(key, account, "700"), ErrorCode.INSUFFICIENT_BALANCE);
        verify(externalBankApi, never()).send(any());
        accountApi.deposit(newKey(), account, new BigDecimal("500"));

        assertThat(transfer(key, account, "700").status()).isEqualTo(InterbankTransferStatus.SUCCEEDED);
    }

    @Test
    void 결과를_모르면_보류를_유지하고_알린다() {
        String account = openWith("1000");
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.UNKNOWN);

        InterbankTransferResult result = transfer(newKey(), account, "700");

        assertThat(result.status()).isEqualTo(InterbankTransferStatus.UNKNOWN);
        assertThat(balance(account)).isEqualTo("1000");
        assertThat(held(account)).isEqualTo("700");
        verify(errorReporter).reportInterbankOutcomeUnknown();
    }

    @Test
    void 요청이_상대에_닿지_않았으면_실패로_닫고_보류를_푼다() {
        String account = openWith("1000");
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.NOT_DELIVERED);

        InterbankTransferResult result = transfer(newKey(), account, "700");

        assertThat(result.status()).isEqualTo(InterbankTransferStatus.FAILED);
        assertThat(held(account)).isEqualTo("0");
    }

    @Test
    void 같은_멱등키로_다시_와도_다시_보내지_않고_같은_송금을_돌려준다() {
        String account = openWith("1000");
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.COMPLETED);
        IdempotencyKey key = newKey();

        InterbankTransferResult first = transfer(key, account, "700");
        InterbankTransferResult second = transfer(key, account, "700");

        assertThat(second.transactionId()).isEqualTo(first.transactionId());
        assertThat(balance(account)).isEqualTo("300");
        verify(externalBankApi, times(1)).send(any());
    }

    @Test
    void 같은_멱등키에_내용이_다르면_거부한다() {
        String account = openWith("1000");
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.COMPLETED);
        IdempotencyKey key = newKey();
        transfer(key, account, "700");

        assertRejected(() -> transfer(key, account, "100"), ErrorCode.IDEMPOTENCY_KEY_REUSED);
    }

    @Test
    void 결과를_모르는_송금을_조회해_완료면_확정한다() {
        String account = openWith("1000");
        UUID id = unknownTransfer(account);
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.COMPLETED);

        flow.resolve(open(id, InterbankTransferStatus.UNKNOWN, Duration.ofMinutes(2)));

        assertThat(status(account, id)).isEqualTo(InterbankTransferStatus.SUCCEEDED);
        assertThat(balance(account)).isEqualTo("300");
    }

    @Test
    void 조회해서_거절이면_보류를_푼다() {
        String account = openWith("1000");
        UUID id = unknownTransfer(account);
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.REJECTED);

        flow.resolve(open(id, InterbankTransferStatus.UNKNOWN, Duration.ofMinutes(2)));

        assertThat(status(account, id)).isEqualTo(InterbankTransferStatus.FAILED);
        assertThat(held(account)).isEqualTo("0");
    }

    @Test
    void 처리_마감_전의_요청_없음은_실패가_아니라_보류를_유지한다() {
        String account = openWith("1000");
        UUID id = unknownTransfer(account);
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.NOT_FOUND);

        flow.resolve(open(id, InterbankTransferStatus.UNKNOWN, Duration.ofMinutes(2)));

        assertThat(status(account, id)).isEqualTo(InterbankTransferStatus.UNKNOWN);
        assertThat(held(account)).isEqualTo("700");
    }

    @Test
    void 처리_마감이_지난_요청_없음은_실패로_닫고_보류를_푼다() {
        String account = openWith("1000");
        UUID id = unknownTransfer(account);
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.NOT_FOUND);

        flow.resolve(open(id, InterbankTransferStatus.UNKNOWN, Duration.ofMinutes(12)));

        assertThat(status(account, id)).isEqualTo(InterbankTransferStatus.FAILED);
        assertThat(held(account)).isEqualTo("0");
    }

    @Test
    void 삼십분이_지나도_모르면_수동_확인으로_넘기고_한_번만_알린다() {
        String account = openWith("1000");
        UUID id = unknownTransfer(account);
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.UNKNOWN);

        flow.resolve(open(id, InterbankTransferStatus.UNKNOWN, Duration.ofMinutes(31)));
        flow.resolve(open(id, InterbankTransferStatus.MANUAL_REVIEW, Duration.ofMinutes(32)));

        assertThat(status(account, id)).isEqualTo(InterbankTransferStatus.MANUAL_REVIEW);
        assertThat(held(account)).isEqualTo("700");
        verify(errorReporter, times(1)).reportInterbankManualReview();
    }

    @Test
    void 수동_확인_중에도_조회로_결과가_나오면_닫는다() {
        String account = openWith("1000");
        UUID id = unknownTransfer(account);
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.UNKNOWN);
        flow.resolve(open(id, InterbankTransferStatus.UNKNOWN, Duration.ofMinutes(31)));
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.COMPLETED);

        flow.resolve(open(id, InterbankTransferStatus.MANUAL_REVIEW, Duration.ofMinutes(40)));

        assertThat(status(account, id)).isEqualTo(InterbankTransferStatus.SUCCEEDED);
    }

    @Test
    void 보류_전에_멈춘_송금은_보류가_없으면_실패로_닫는다() {
        String account = openWith("1000");
        UUID id = store.claim(newKey(), account, "088", "100-0000000001", new BigDecimal("700"))
                .transfer()
                .transactionId();

        flow.resolve(open(id, InterbankTransferStatus.REQUESTED, Duration.ofMinutes(2)));

        assertThat(status(account, id)).isEqualTo(InterbankTransferStatus.FAILED);
        verify(externalBankApi, never()).inquire(any());
    }

    @Test
    void 보류_직후에_멈춘_송금은_보류를_이어받아_조회로_닫는다() {
        String account = openWith("1000");
        UUID id = store.claim(newKey(), account, "088", "100-0000000001", new BigDecimal("700"))
                .transfer()
                .transactionId();
        accountApi.placeHold(id, account, new BigDecimal("700"));
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.COMPLETED);

        flow.resolve(open(id, InterbankTransferStatus.REQUESTED, Duration.ofMinutes(2)));

        assertThat(status(account, id)).isEqualTo(InterbankTransferStatus.SUCCEEDED);
        assertThat(balance(account)).isEqualTo("300");
    }

    @Test
    void 확정_뒤_송금_건을_닫기_전에_멈춰도_다시_확정하지_않고_닫는다() {
        String account = openWith("1000");
        UUID id = unknownTransfer(account);
        accountApi.settleHold(id); // 계정계 확정까지 되고 송금 건은 열린 채 멈췄다
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.COMPLETED);

        flow.resolve(open(id, InterbankTransferStatus.UNKNOWN, Duration.ofMinutes(2)));

        assertThat(status(account, id)).isEqualTo(InterbankTransferStatus.SUCCEEDED);
        assertThat(balance(account)).isEqualTo("300");
    }

    @Test
    void 보류가_늦어_복구가_먼저_실패로_닫았으면_보내지_않고_보류를_푼다() {
        String account = openWith("1000");
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.COMPLETED);
        // 보류가 커밋되기 직전에 복구 작업이 "보류 없음"을 보고 송금 건을 실패로 닫았다
        doAnswer(call -> {
                    store.complete(call.getArgument(0), InterbankTransferStore.Outcome.FAILED);
                    return call.callRealMethod();
                })
                .when(accountApi)
                .placeHold(any(), any(), any());

        InterbankTransferResult result = transfer(newKey(), account, "700");

        assertThat(result.status()).isEqualTo(InterbankTransferStatus.FAILED);
        verify(externalBankApi, never()).send(any());
        assertThat(balance(account)).isEqualTo("1000");
        assertThat(held(account)).isEqualTo("0");
    }

    @Test
    void 같은_키의_앞_요청이_보류_전이면_처리_중으로_답한다() {
        String account = openWith("1000");
        IdempotencyKey key = newKey();
        store.claim(key, account, "088", "100-0000000001", new BigDecimal("700"));

        assertRejected(() -> transfer(key, account, "700"), ErrorCode.INTERBANK_TRANSFER_IN_PROGRESS);
    }

    // 결과 모름으로 끝난 송금(보류 700)
    private UUID unknownTransfer(String account) {
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.UNKNOWN);
        return transfer(newKey(), account, "700").transactionId();
    }

    // 요청한 지 age 가 지난 것처럼 조회 대상을 만든다
    private static OpenInterbankTransfer open(UUID id, InterbankTransferStatus status, Duration age) {
        return new OpenInterbankTransfer(id, status, Instant.now().minus(age));
    }

    private InterbankTransferResult transfer(IdempotencyKey key, String account, String amount) {
        return flow.transfer(key, account, "088", "100-0000000001", new BigDecimal(amount));
    }

    private InterbankTransferStatus status(String account, UUID id) {
        return flow.find(account, id).status();
    }

    private String balance(String account) {
        return TestAccounts.balanceOf(jdbcClient, account);
    }

    private String held(String account) {
        return jdbcClient
                .sql("SELECT held_amount::text FROM accounts WHERE account_number = :no")
                .param("no", account)
                .query(String.class)
                .single();
    }

    private String openWith(String amount) {
        String account = accountApi.open("홍길동").accountNumber();
        committedAccounts.add(account);
        accountApi.deposit(newKey(), account, new BigDecimal(amount));
        return account;
    }
}
