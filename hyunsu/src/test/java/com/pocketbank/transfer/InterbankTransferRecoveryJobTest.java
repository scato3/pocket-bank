package com.pocketbank.transfer;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.pocketbank.account.AccountApi;
import com.pocketbank.account.InterbankTransferStatus;
import com.pocketbank.account.OpenInterbankTransfer;
import com.pocketbank.shared.ErrorReporter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

// 복구 작업은 요청한 지 minAge 가 지난 송금만 가져와, 한 건이 실패해도 나머지를 조회한다
class InterbankTransferRecoveryJobTest {

    private static final Instant NOW = Instant.parse("2026-12-08T01:00:00Z");

    final AccountApi accountApi = mock(AccountApi.class);
    final InterbankTransferFlow flow = mock(InterbankTransferFlow.class);
    final ErrorReporter errorReporter = mock(ErrorReporter.class);

    @Test
    void 한_건이_실패해도_나머지를_조회하고_실패는_알린다() {
        OpenInterbankTransfer first = open();
        OpenInterbankTransfer second = open();
        when(accountApi.openInterbankTransfers(any())).thenReturn(List.of(first, second));
        RuntimeException failure = new IllegalStateException("boom");
        doThrow(failure).when(flow).resolve(first);

        job().recover();

        verify(flow).resolve(second);
        verify(errorReporter).reportUnexpected(failure);
    }

    @Test
    void 요청한_지_minAge가_지난_송금만_가져온다() {
        when(accountApi.openInterbankTransfers(any())).thenReturn(List.of());

        job().recover();

        verify(accountApi).openInterbankTransfers(NOW.minus(Duration.ofMinutes(1)));
    }

    private InterbankTransferRecoveryJob job() {
        InterbankRecoveryProperties properties =
                new InterbankRecoveryProperties(Duration.ofMinutes(1), Duration.ofMinutes(11), Duration.ofMinutes(30));
        return new InterbankTransferRecoveryJob(
                accountApi, flow, properties, errorReporter, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static OpenInterbankTransfer open() {
        return new OpenInterbankTransfer(UUID.randomUUID(), InterbankTransferStatus.UNKNOWN, NOW.minusSeconds(120));
    }
}
