package com.pocketbank.transfer;

import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.external.ExternalBankApi;
import com.pocketbank.external.InquiryOutcome;
import com.pocketbank.external.TransferOutcome;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import com.pocketbank.transfer.AccountHolds.Status;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.ResourceAccessException;

// 타행 송금 흐름: 송금 건 선점 → 계정계 보류 → 상대 은행 호출(트랜잭션 밖) → 확정·해제 → 송금 건 닫기, 그리고 복구(resolve)
// 계정계는 메모리 가짜(FakeAccountHolds)다. 송금 건은 실제 DB 에 커밋된다
@DataJpaTest
@Import({
    TestcontainersConfiguration.class,
    InterbankTransferFlow.class,
    InterbankTransferStore.class,
    InterbankTransferFlowTest.Config.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class InterbankTransferFlowTest {

    private static final UUID CUSTOMER = UUID.fromString("00000000-0000-0000-0000-00000000c0de");

    static final String ACCOUNT = "100-0000000001";

    @Autowired
    InterbankTransferFlow flow;

    @Autowired
    InterbankTransferStore store;

    @Autowired
    FakeAccountHolds accountHolds;

    @Autowired
    JdbcClient jdbcClient;

    @MockitoBean
    ExternalBankApi externalBankApi;

    @MockitoBean
    InterbankAlerts alerts;

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {

        @Bean
        FakeAccountHolds fakeAccountHolds() {
            return new FakeAccountHolds();
        }

        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }
    }

    @BeforeEach
    void 계좌_열기() {
        accountHolds.reset();
        accountHolds.open(ACCOUNT, "1000");
    }

    @AfterEach
    void 송금_건_지우기() {
        jdbcClient.sql("DELETE FROM interbank_transfers").update();
    }

    @Test
    void 상대_은행을_기다리는_동안_DB_트랜잭션을_쥐지_않고_완료면_보류를_확정한다() {
        AtomicBoolean transactionDuringCall = new AtomicBoolean(true);
        when(externalBankApi.send(any())).thenAnswer(call -> {
            transactionDuringCall.set(TransactionSynchronizationManager.isActualTransactionActive());
            return TransferOutcome.COMPLETED;
        });

        InterbankTransferResult result = transfer(newKey(), "700");

        assertThat(transactionDuringCall).isFalse();
        assertThat(result.status()).isEqualTo(InterbankTransferStatus.SUCCEEDED);
        assertThat(result.amount()).isEqualByComparingTo("700");
        assertThat(accountHolds.balance(ACCOUNT)).isEqualTo("300");
        assertThat(accountHolds.held(ACCOUNT)).isEqualTo("0");
    }

    @Test
    void 보류가_거절되면_업무_오류를_그대로_주고_같은_키로_다시_처리할_수_있다() {
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.COMPLETED);
        String key = newKey();

        assertRejected(() -> transfer(key, "1500"), ErrorCode.INSUFFICIENT_BALANCE);
        verify(externalBankApi, never()).send(any());
        accountHolds.open(ACCOUNT, "2000");

        assertThat(transfer(key, "1500").status()).isEqualTo(InterbankTransferStatus.SUCCEEDED);
    }

    @Test
    void 계정계_락_충돌로_거절되면_같은_키로_바로_다시_보낼_수_있다() {
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.COMPLETED);
        accountHolds.beforeNextPlace(id -> {
            throw new BusinessException(ErrorCode.CONCURRENT_TRANSACTION);
        });
        String key = newKey();

        assertRejected(() -> transfer(key, "700"), ErrorCode.CONCURRENT_TRANSACTION);

        assertThat(transfer(key, "700").status()).isEqualTo(InterbankTransferStatus.SUCCEEDED);
    }

    @Test
    void 보류_응답을_못_받으면_보내지_않고_REQUESTED로_두고_복구가_무효로_확정해_실패로_닫는다() {
        accountHolds.beforeNextPlace(id -> {
            throw new ResourceAccessException("read timed out");
        });

        InterbankTransferResult result = transfer(newKey(), "700");

        assertThat(result.status()).isEqualTo(InterbankTransferStatus.REQUESTED);
        verify(externalBankApi, never()).send(any());
        UUID id = result.transactionId();

        flow.resolve(open(id, InterbankTransferStatus.REQUESTED, Duration.ofMinutes(2)));

        assertThat(status(id)).isEqualTo(InterbankTransferStatus.FAILED);
        assertThat(accountHolds.statusOf(id)).isEqualTo(Status.VOIDED);
        // 늦게 도착한 묶기는 무효 번호라 묶이지 않는다
        assertRejected(() -> accountHolds.place(id, CUSTOMER, ACCOUNT, new BigDecimal("700")), ErrorCode.HOLD_VOIDED);
        assertThat(accountHolds.held(ACCOUNT)).isEqualTo("0");
    }

    @Test
    void 복구가_먼저_무효로_남겼으면_보내지_않고_송금_건은_복구에_맡긴다() {
        // 묶기 요청이 늦게 도착하는 사이 복구 작업이 "보류 없음"으로 무효를 남겼다
        accountHolds.beforeNextPlace(accountHolds::voidHold);

        InterbankTransferResult result = transfer(newKey(), "700");

        assertThat(result.status()).isEqualTo(InterbankTransferStatus.REQUESTED);
        assertThat(status(result.transactionId())).isEqualTo(InterbankTransferStatus.REQUESTED);
        verify(externalBankApi, never()).send(any());
        assertThat(accountHolds.held(ACCOUNT)).isEqualTo("0");
    }

    @Test
    void 결과를_모르면_보류를_유지하고_알린다() {
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.UNKNOWN);

        InterbankTransferResult result = transfer(newKey(), "700");

        assertThat(result.status()).isEqualTo(InterbankTransferStatus.UNKNOWN);
        assertThat(accountHolds.balance(ACCOUNT)).isEqualTo("1000");
        assertThat(accountHolds.held(ACCOUNT)).isEqualTo("700");
        verify(alerts).reportOutcomeUnknown();
    }

    @Test
    void 요청이_상대에_닿지_않았으면_실패로_닫고_보류를_푼다() {
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.NOT_DELIVERED);

        InterbankTransferResult result = transfer(newKey(), "700");

        assertThat(result.status()).isEqualTo(InterbankTransferStatus.FAILED);
        assertThat(accountHolds.held(ACCOUNT)).isEqualTo("0");
    }

    @Test
    void 상대_은행은_완료했는데_확정_응답을_못_받으면_송금_건을_열어_두고_복구가_확정한다() {
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.COMPLETED);
        accountHolds.failSettle(() -> new ResourceAccessException("read timed out"));

        InterbankTransferResult result = transfer(newKey(), "700");

        assertThat(result.status()).isEqualTo(InterbankTransferStatus.PENDING);
        accountHolds.failSettle(null);
        when(externalBankApi.inquire(result.transactionId())).thenReturn(InquiryOutcome.COMPLETED);

        flow.resolve(open(result.transactionId(), InterbankTransferStatus.PENDING, Duration.ofMinutes(2)));

        assertThat(status(result.transactionId())).isEqualTo(InterbankTransferStatus.SUCCEEDED);
        assertThat(accountHolds.balance(ACCOUNT)).isEqualTo("300");
    }

    @Test
    void 상대_은행은_완료했는데_확정이_락_충돌로_거절되면_다시_시도하라고_하지_않고_열어_둔다() {
        // 돈은 이미 나갔다. 409 "다시 시도"를 고객에게 그대로 주면 새 키로 다시 보내 두 번 송금된다
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.COMPLETED);
        accountHolds.failSettle(() -> new BusinessException(ErrorCode.CONCURRENT_TRANSACTION));

        InterbankTransferResult result = transfer(newKey(), "700");

        assertThat(result.status()).isEqualTo(InterbankTransferStatus.PENDING);
    }

    @Test
    void 같은_멱등키로_다시_와도_다시_보내지_않고_같은_송금을_돌려준다() {
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.COMPLETED);
        String key = newKey();

        InterbankTransferResult first = transfer(key, "700");
        InterbankTransferResult second = transfer(key, "700");

        assertThat(second.transactionId()).isEqualTo(first.transactionId());
        assertThat(accountHolds.balance(ACCOUNT)).isEqualTo("300");
        verify(externalBankApi, times(1)).send(any());
    }

    @Test
    void 같은_멱등키에_내용이_다르면_거부한다() {
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.COMPLETED);
        String key = newKey();
        transfer(key, "700");

        assertRejected(() -> transfer(key, "100"), ErrorCode.IDEMPOTENCY_KEY_REUSED);
    }

    @Test
    void 결과를_모르는_송금을_조회해_완료면_확정한다() {
        UUID id = unknownTransfer();
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.COMPLETED);

        flow.resolve(open(id, InterbankTransferStatus.UNKNOWN, Duration.ofMinutes(2)));

        assertThat(status(id)).isEqualTo(InterbankTransferStatus.SUCCEEDED);
        assertThat(accountHolds.balance(ACCOUNT)).isEqualTo("300");
    }

    @Test
    void 조회해서_거절이면_보류를_푼다() {
        UUID id = unknownTransfer();
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.REJECTED);

        flow.resolve(open(id, InterbankTransferStatus.UNKNOWN, Duration.ofMinutes(2)));

        assertThat(status(id)).isEqualTo(InterbankTransferStatus.FAILED);
        assertThat(accountHolds.held(ACCOUNT)).isEqualTo("0");
    }

    @Test
    void 처리_마감_전의_요청_없음은_실패가_아니라_보류를_유지한다() {
        UUID id = unknownTransfer();
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.NOT_FOUND);

        flow.resolve(open(id, InterbankTransferStatus.UNKNOWN, Duration.ofMinutes(2)));

        assertThat(status(id)).isEqualTo(InterbankTransferStatus.UNKNOWN);
        assertThat(accountHolds.held(ACCOUNT)).isEqualTo("700");
    }

    @Test
    void 처리_마감이_지난_요청_없음은_실패로_닫고_보류를_푼다() {
        UUID id = unknownTransfer();
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.NOT_FOUND);

        flow.resolve(open(id, InterbankTransferStatus.UNKNOWN, Duration.ofMinutes(12)));

        assertThat(status(id)).isEqualTo(InterbankTransferStatus.FAILED);
        assertThat(accountHolds.held(ACCOUNT)).isEqualTo("0");
    }

    @Test
    void 삼십분이_지나도_모르면_수동_확인으로_넘기고_한_번만_알린다() {
        UUID id = unknownTransfer();
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.UNKNOWN);

        flow.resolve(open(id, InterbankTransferStatus.UNKNOWN, Duration.ofMinutes(31)));
        flow.resolve(open(id, InterbankTransferStatus.MANUAL_REVIEW, Duration.ofMinutes(32)));

        assertThat(status(id)).isEqualTo(InterbankTransferStatus.MANUAL_REVIEW);
        assertThat(accountHolds.held(ACCOUNT)).isEqualTo("700");
        verify(alerts, times(1)).reportManualReview();
    }

    @Test
    void 수동_확인_중에도_조회로_결과가_나오면_닫는다() {
        UUID id = unknownTransfer();
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.UNKNOWN);
        flow.resolve(open(id, InterbankTransferStatus.UNKNOWN, Duration.ofMinutes(31)));
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.COMPLETED);

        flow.resolve(open(id, InterbankTransferStatus.MANUAL_REVIEW, Duration.ofMinutes(40)));

        assertThat(status(id)).isEqualTo(InterbankTransferStatus.SUCCEEDED);
    }

    @Test
    void 보류_전에_멈춘_송금은_무효로_남기고_실패로_닫는다() {
        UUID id = store.claim(newKey(), CUSTOMER, ACCOUNT, "088", "100-0000000002", new BigDecimal("700"))
                .transfer()
                .transactionId();

        flow.resolve(open(id, InterbankTransferStatus.REQUESTED, Duration.ofMinutes(2)));

        assertThat(status(id)).isEqualTo(InterbankTransferStatus.FAILED);
        assertThat(accountHolds.statusOf(id)).isEqualTo(Status.VOIDED);
        verify(externalBankApi, never()).inquire(any());
    }

    @Test
    void 보류_직후에_멈춘_송금은_보내지_않았으니_조회_없이_보류를_풀고_실패로_닫는다() {
        UUID id = store.claim(newKey(), CUSTOMER, ACCOUNT, "088", "100-0000000002", new BigDecimal("700"))
                .transfer()
                .transactionId();
        accountHolds.place(id, CUSTOMER, ACCOUNT, new BigDecimal("700"));

        flow.resolve(open(id, InterbankTransferStatus.REQUESTED, Duration.ofMinutes(2)));

        assertThat(status(id)).isEqualTo(InterbankTransferStatus.FAILED);
        assertThat(accountHolds.held(ACCOUNT)).isEqualTo("0");
        verify(externalBankApi, never()).inquire(any());
    }

    @Test
    void 확정_뒤_송금_건을_닫기_전에_멈춰도_다시_확정하지_않고_닫는다() {
        UUID id = unknownTransfer();
        accountHolds.settle(id); // 계정계 확정까지 되고 송금 건은 열린 채 멈췄다
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.COMPLETED);

        flow.resolve(open(id, InterbankTransferStatus.UNKNOWN, Duration.ofMinutes(2)));

        assertThat(status(id)).isEqualTo(InterbankTransferStatus.SUCCEEDED);
        assertThat(accountHolds.balance(ACCOUNT)).isEqualTo("300");
    }

    @Test
    void 묶은_뒤_멈춘_사이_복구가_송금_건을_이어받았으면_요청은_보내지_않는다() {
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.COMPLETED);
        when(externalBankApi.inquire(any())).thenReturn(InquiryOutcome.NOT_FOUND);
        // 요청 스레드가 묶은 뒤 멈춘 사이 복구 작업이 같은 송금 건을 처리한다
        accountHolds.afterNextPlace(
                id -> flow.resolve(open(id, InterbankTransferStatus.REQUESTED, Duration.ofMinutes(2))));

        InterbankTransferResult result = transfer(newKey(), "700");

        verify(externalBankApi, never()).send(any());
        assertThat(result.status()).isEqualTo(InterbankTransferStatus.FAILED);
        assertThat(accountHolds.held(ACCOUNT)).isEqualTo("0");
    }

    @Test
    void 묶은_뒤_멈춘_사이_복구가_송금_건을_옮기고_처리하는_중이면_요청은_보내지_않는다() {
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.COMPLETED);
        // 복구 작업이 무효 기록으로 보류를 확인하고 송금 건을 옮긴 뒤, 아직 닫지 않은 순간이다
        accountHolds.afterNextPlace(id -> {
            accountHolds.voidHold(id);
            store.markPending(id, new BigDecimal("700"));
        });

        transfer(newKey(), "700");

        verify(externalBankApi, never()).send(any());
    }

    @Test
    void 요청이_먼저_보내기로_옮겼으면_복구는_보류를_풀지_않고_조회로_닫는다() {
        UUID id = store.claim(newKey(), CUSTOMER, ACCOUNT, "088", "100-0000000002", new BigDecimal("700"))
                .transfer()
                .transactionId();
        accountHolds.place(id, CUSTOMER, ACCOUNT, new BigDecimal("700"));
        store.markPending(id, new BigDecimal("700")); // 요청 스레드가 보내기 직전이다
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.NOT_FOUND);

        flow.resolve(open(id, InterbankTransferStatus.REQUESTED, Duration.ofMinutes(2)));

        assertThat(status(id)).isEqualTo(InterbankTransferStatus.UNKNOWN);
        assertThat(accountHolds.held(ACCOUNT)).isEqualTo("700");
    }

    @Test
    void 같은_키의_앞_요청이_보류_전이면_처리_중으로_답한다() {
        String key = newKey();
        store.claim(key, CUSTOMER, ACCOUNT, "088", "100-0000000002", new BigDecimal("700"));

        assertRejected(() -> transfer(key, "700"), ErrorCode.INTERBANK_TRANSFER_IN_PROGRESS);
    }

    @Test
    void 보류에는_송금을_요청한_고객_id를_넘긴다() {
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.COMPLETED);

        UUID id = transfer(newKey(), "700").transactionId();

        assertThat(accountHolds.customerOf(id)).isEqualTo(CUSTOMER);
    }

    @Test
    void 남의_송금_상태는_없는_송금처럼_답한다() {
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.COMPLETED);
        UUID id = transfer(newKey(), "700").transactionId();

        assertRejected(() -> flow.find(UUID.randomUUID(), ACCOUNT, id), ErrorCode.TRANSACTION_NOT_FOUND);
    }

    @Test
    void 남이_같은_멱등키로_보내면_첫_송금을_돌려주지_않는다() {
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.COMPLETED);
        String key = newKey();
        transfer(key, "700");

        assertRejected(
                () -> flow.transfer(key, UUID.randomUUID(), ACCOUNT, "088", "100-0000000002", new BigDecimal("700")),
                ErrorCode.IDEMPOTENCY_KEY_REUSED);
    }

    // 결과 모름으로 끝난 송금(보류 700)
    private UUID unknownTransfer() {
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.UNKNOWN);
        return transfer(newKey(), "700").transactionId();
    }

    // 요청한 지 age 가 지난 것처럼 조회 대상을 만든다
    private static OpenInterbankTransfer open(UUID id, InterbankTransferStatus status, Duration age) {
        return new OpenInterbankTransfer(id, status, Instant.now().minus(age));
    }

    private InterbankTransferResult transfer(String key, String amount) {
        return flow.transfer(key, CUSTOMER, ACCOUNT, "088", "100-0000000002", new BigDecimal(amount));
    }

    private InterbankTransferStatus status(UUID id) {
        return flow.find(CUSTOMER, ACCOUNT, id).status();
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }
}
