package com.pocketbank.transfer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.external.ExternalBankApi;
import com.pocketbank.external.InquiryOutcome;
import com.pocketbank.external.TransferOutcome;
import com.pocketbank.shared.ErrorReporter;
import com.pocketbank.shared.SchedulerLockConfig;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

// 인스턴스 두 개가 같은 분에 복구 작업을 돌리는 장면. 같은 빈을 두 스레드로 불러 흉내 낸다
// 상대 은행 조회는 두 번째 조회가 오거나 1초가 지날 때까지 기다려, 두 작업이 같은 송금을 동시에 보게 만든다
@DataJpaTest(properties = "pocketbank.interbank-recovery.min-age=0s")
@Import({
    TestcontainersConfiguration.class,
    InterbankTransferFlow.class,
    InterbankTransferStore.class,
    InterbankTransferRecoveryJob.class,
    ErrorReporter.class,
    InterbankTransferRecoveryJobInstancesTest.Config.class
})
@ImportAutoConfiguration(SchedulerLockConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class InterbankTransferRecoveryJobInstancesTest {

    private static final UUID CUSTOMER = UUID.fromString("00000000-0000-0000-0000-00000000c0de");

    static final String ACCOUNT = "100-0000000001";

    @Autowired
    InterbankTransferRecoveryJob recoveryJob;

    @Autowired
    InterbankTransferFlow flow;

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

    @AfterEach
    void 송금_건과_잠금_지우기() {
        jdbcClient.sql("DELETE FROM interbank_transfers").update();
        // 잠금은 lockAtLeastFor 동안 남아 다음 테스트의 실행을 건너뛰게 한다. 행을 지우면 ShedLock 이 다시 만들지 않아 풀기만 한다
        jdbcClient
                .sql("UPDATE shedlock SET lock_until = timezone('utc', CURRENT_TIMESTAMP)")
                .update();
    }

    @Test
    void 두_인스턴스가_같은_분에_돌려도_상대_은행에_한_번만_조회한다() throws Exception {
        accountHolds.reset();
        accountHolds.open(ACCOUNT, "1000");
        when(externalBankApi.send(any())).thenReturn(TransferOutcome.UNKNOWN);
        UUID id = flow.transfer(
                        UUID.randomUUID().toString(), CUSTOMER, ACCOUNT, "088", "100-0000000002", new BigDecimal("700"))
                .transactionId();
        // 다른 테스트가 남긴 열린 송금도 복구 대상이라 이 송금의 조회만 센다
        when(externalBankApi.inquire(any())).thenReturn(InquiryOutcome.UNKNOWN);
        AtomicInteger inquiries = new AtomicInteger();
        CountDownLatch bothArrived = new CountDownLatch(2);
        when(externalBankApi.inquire(id)).thenAnswer(call -> {
            inquiries.incrementAndGet();
            bothArrived.countDown();
            bothArrived.await(1, TimeUnit.SECONDS);
            return InquiryOutcome.UNKNOWN;
        });

        CompletableFuture<Void> first = CompletableFuture.runAsync(recoveryJob::recover);
        CompletableFuture<Void> second = CompletableFuture.runAsync(recoveryJob::recover);
        CompletableFuture.allOf(first, second).get(10, TimeUnit.SECONDS);

        assertThat(inquiries).hasValue(1);
    }
}
