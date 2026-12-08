package com.pocketbank.transfer;

import static com.pocketbank.TestIdempotencyKeys.newKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.pocketbank.TestAccounts;
import com.pocketbank.account.AccountApi;
import com.pocketbank.account.IdempotencyKey;
import com.pocketbank.account.InterbankTransferResult;
import com.pocketbank.account.InterbankTransferStatus;
import com.pocketbank.account.OpenInterbankTransfer;
import com.pocketbank.account.domain.AccountDomainTestConfig;
import com.pocketbank.external.ExternalBankApi;
import com.pocketbank.external.InquiryOutcome;
import com.pocketbank.external.TransferOutcome;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

// 채널계의 타행 송금 흐름: 보류(커밋) → 상대 은행 호출(트랜잭션 밖) → 결과 반영(커밋)
// 실제로 커밋되는 흐름을 보려고 테스트 트랜잭션을 끈다. 만든 계좌는 직접 지운다
@DataJpaTest
@Import({AccountDomainTestConfig.class, InterbankTransferFlow.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class InterbankTransferFlowTest {

    @Autowired
    InterbankTransferFlow flow;

    @Autowired
    AccountApi accountApi;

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
    void 상대_은행을_기다리는_동안_DB_트랜잭션과_커넥션을_쥐지_않는다() {
        String account = openWith("1000");
        AtomicBoolean transactionDuringCall = new AtomicBoolean(true);
        when(externalBankApi.send(any())).thenAnswer(call -> {
            transactionDuringCall.set(TransactionSynchronizationManager.isActualTransactionActive());
            return TransferOutcome.COMPLETED;
        });

        InterbankTransferResult result = transfer(newKey(), account);

        assertThat(transactionDuringCall).isFalse();
        assertThat(result.status()).isEqualTo(InterbankTransferStatus.SUCCEEDED);
        assertThat(result.balance()).isEqualByComparingTo("300");
    }

    @Test
    void 결과를_모르면_보류를_유지하고_알린다() {
        String account = openWith("1000");
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.UNKNOWN);

        InterbankTransferResult result = transfer(newKey(), account);

        assertThat(result.status()).isEqualTo(InterbankTransferStatus.UNKNOWN);
        assertThat(result.balance()).isEqualByComparingTo("1000");
        assertThat(result.availableBalance()).isEqualByComparingTo("300");
        verify(errorReporter).reportInterbankOutcomeUnknown();
    }

    @Test
    void 요청이_상대에_닿지_않았으면_실패로_닫고_보류를_푼다() {
        String account = openWith("1000");
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.NOT_DELIVERED);

        InterbankTransferResult result = transfer(newKey(), account);

        assertThat(result.status()).isEqualTo(InterbankTransferStatus.FAILED);
        assertThat(result.availableBalance()).isEqualByComparingTo("1000");
    }

    @Test
    void 같은_멱등키로_다시_와도_결과를_아는_송금은_상대_은행에_다시_보내지_않는다() {
        String account = openWith("1000");
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.COMPLETED);
        IdempotencyKey key = newKey();

        InterbankTransferResult first = transfer(key, account);
        InterbankTransferResult second = transfer(key, account);

        assertThat(second.transactionId()).isEqualTo(first.transactionId());
        assertThat(second.balance()).isEqualByComparingTo("300");
        verify(externalBankApi, times(1)).send(any());
    }

    @Test
    void 결과_반영_전에_멈춘_송금을_같은_키로_다시_요청해도_다시_보내지_않고_보류를_유지한다() {
        String account = openWith("1000");
        IdempotencyKey key = newKey();
        // 첫 요청이 상대 은행에 닿은 뒤 결과를 반영하기 전에 앱이 멈췄다(송금 건은 PENDING)
        accountApi.requestInterbankTransfer(key, account, "088", "100-0000000001", new BigDecimal("700"));
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.NOT_DELIVERED);

        InterbankTransferResult retried = transfer(key, account);

        assertThat(retried.status()).isEqualTo(InterbankTransferStatus.PENDING);
        assertThat(retried.availableBalance()).isEqualByComparingTo("300");
        verify(externalBankApi, times(0)).send(any());
    }

    @Test
    void 결과를_모르는_송금을_조회해_완료면_확정한다() {
        String account = openWith("1000");
        UUID id = unknownTransfer(account);
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.COMPLETED);

        flow.resolve(open(id, Duration.ofMinutes(2)));

        assertThat(status(account, id)).isEqualTo(InterbankTransferStatus.SUCCEEDED);
        assertThat(accountApi.interbankTransfer(account, id).balance()).isEqualByComparingTo("300");
    }

    @Test
    void 조회해서_거절이면_보류를_푼다() {
        String account = openWith("1000");
        UUID id = unknownTransfer(account);
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.REJECTED);

        flow.resolve(open(id, Duration.ofMinutes(2)));

        assertThat(status(account, id)).isEqualTo(InterbankTransferStatus.FAILED);
        assertThat(accountApi.interbankTransfer(account, id).availableBalance()).isEqualByComparingTo("1000");
    }

    @Test
    void 처리_마감_전의_요청_없음은_실패가_아니라_보류를_유지한다() {
        String account = openWith("1000");
        UUID id = unknownTransfer(account);
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.NOT_FOUND);

        flow.resolve(open(id, Duration.ofMinutes(2)));

        assertThat(status(account, id)).isEqualTo(InterbankTransferStatus.UNKNOWN);
        assertThat(accountApi.interbankTransfer(account, id).availableBalance()).isEqualByComparingTo("300");
    }

    @Test
    void 처리_마감이_지난_요청_없음은_실패로_닫고_보류를_푼다() {
        String account = openWith("1000");
        UUID id = unknownTransfer(account);
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.NOT_FOUND);

        flow.resolve(open(id, Duration.ofMinutes(12)));

        assertThat(status(account, id)).isEqualTo(InterbankTransferStatus.FAILED);
        assertThat(accountApi.interbankTransfer(account, id).availableBalance()).isEqualByComparingTo("1000");
    }

    @Test
    void 삼십분이_지나도_모르면_수동_확인으로_넘기고_한_번만_알린다() {
        String account = openWith("1000");
        UUID id = unknownTransfer(account);
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.UNKNOWN);

        flow.resolve(open(id, Duration.ofMinutes(31)));
        flow.resolve(open(id, Duration.ofMinutes(32)));

        assertThat(status(account, id)).isEqualTo(InterbankTransferStatus.MANUAL_REVIEW);
        assertThat(accountApi.interbankTransfer(account, id).availableBalance()).isEqualByComparingTo("300");
        verify(errorReporter, times(1)).reportInterbankManualReview();
    }

    @Test
    void 수동_확인_중에도_조회로_결과가_나오면_닫는다() {
        String account = openWith("1000");
        UUID id = unknownTransfer(account);
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.UNKNOWN);
        flow.resolve(open(id, Duration.ofMinutes(31)));
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.COMPLETED);

        flow.resolve(open(id, Duration.ofMinutes(40)));

        assertThat(status(account, id)).isEqualTo(InterbankTransferStatus.SUCCEEDED);
    }

    @Test
    void 결과_반영_전에_멈춘_PENDING도_조회로_닫는다() {
        String account = openWith("1000");
        UUID id = accountApi
                .requestInterbankTransfer(newKey(), account, "088", "100-0000000001", new BigDecimal("700"))
                .transfer()
                .transactionId();
        when(externalBankApi.inquire(id)).thenReturn(InquiryOutcome.COMPLETED);

        flow.resolve(open(id, Duration.ofMinutes(2)));

        assertThat(status(account, id)).isEqualTo(InterbankTransferStatus.SUCCEEDED);
    }

    // 결과 모름으로 끝난 송금(보류 700)
    private UUID unknownTransfer(String account) {
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.UNKNOWN);
        return transfer(newKey(), account).transactionId();
    }

    // 요청한 지 age 가 지난 것처럼 조회 대상을 만든다
    private OpenInterbankTransfer open(UUID id, Duration age) {
        return new OpenInterbankTransfer(
                id, InterbankTransferStatus.UNKNOWN, Instant.now().minus(age));
    }

    private InterbankTransferStatus status(String account, UUID id) {
        return accountApi.interbankTransfer(account, id).status();
    }

    private InterbankTransferResult transfer(IdempotencyKey key, String account) {
        return flow.transfer(key, account, "088", "100-0000000001", new BigDecimal("700"));
    }

    private String openWith(String amount) {
        String account = accountApi.open("홍길동").accountNumber();
        committedAccounts.add(account);
        accountApi.deposit(newKey(), account, new BigDecimal(amount));
        return account;
    }
}
