package com.pocketbank.transfer;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

// 교차 대사: 오래 묶인 보류 가운데 송금 건이 없거나 끝난 것만 알린다
class HoldReconciliationJobTest {

    private static final Instant NOW = Instant.parse("2026-12-08T18:30:00Z");

    final AccountHolds accountHolds = mock(AccountHolds.class);
    final InterbankTransferStore store = mock(InterbankTransferStore.class);
    final InterbankAlerts alerts = mock(InterbankAlerts.class);

    @Test
    void 송금_건이_닫혔는데_묶인_보류가_있으면_건수를_알린다() {
        UUID open = UUID.randomUUID();
        UUID closed = UUID.randomUUID();
        when(accountHolds.heldBefore(NOW.minus(Duration.ofHours(1)))).thenReturn(List.of(open, closed));
        when(store.findClosedOrMissing(List.of(open, closed))).thenReturn(List.of(closed));

        job().run();

        verify(alerts).reportHoldMismatch(1);
    }

    @Test
    void 모두_열린_송금이면_알리지_않는다() {
        UUID open = UUID.randomUUID();
        when(accountHolds.heldBefore(NOW.minus(Duration.ofHours(1)))).thenReturn(List.of(open));
        when(store.findClosedOrMissing(List.of(open))).thenReturn(List.of());

        job().run();

        verify(alerts, never()).reportHoldMismatch(anyInt());
    }

    private HoldReconciliationJob job() {
        return new HoldReconciliationJob(
                accountHolds, store, alerts, Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofHours(1));
    }
}
