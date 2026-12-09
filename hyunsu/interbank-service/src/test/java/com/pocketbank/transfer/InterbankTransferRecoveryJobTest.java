package com.pocketbank.transfer;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.pocketbank.shared.ErrorReporter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

// 복구 작업은 요청한 지 minAge 가 지난 송금만 가져와, 한 건이 실패해도 나머지를 조회한다
class InterbankTransferRecoveryJobTest {

    private static final Instant NOW = Instant.parse("2026-12-08T01:00:00Z");

    final InterbankTransferStore store = mock(InterbankTransferStore.class);
    final InterbankTransferFlow flow = mock(InterbankTransferFlow.class);
    final ErrorReporter errorReporter = mock(ErrorReporter.class);

    @Test
    void 한_건이_실패해도_나머지를_조회하고_실패는_알린다() {
        OpenInterbankTransfer first = open();
        OpenInterbankTransfer second = open();
        when(store.findOpen(any())).thenReturn(List.of(first, second));
        RuntimeException failure = new IllegalStateException("boom");
        doThrow(failure).when(flow).resolve(first);

        job().recover();

        verify(flow).resolve(second);
        verify(errorReporter).reportUnexpected(failure);
    }

    @Test
    void 요청한_지_minAge가_지난_송금만_가져온다() {
        when(store.findOpen(any())).thenReturn(List.of());

        job().recover();

        verify(store).findOpen(NOW.minus(Duration.ofMinutes(1)));
    }

    @Test
    void 한_회차가_잠금_시간에_가까워지면_남은_송금은_다음_회차로_넘긴다() {
        // 상대 은행이 멈춰 한 건마다 오래 걸리는 장면. 잠금이 풀린 뒤까지 돌면 다른 인스턴스가 같이 돈다
        OpenInterbankTransfer first = open();
        OpenInterbankTransfer second = open();
        OpenInterbankTransfer third = open();
        when(store.findOpen(any())).thenReturn(List.of(first, second, third));
        AtomicReference<Instant> now = new AtomicReference<>(NOW);
        doAnswer(call -> now.updateAndGet(t -> t.plus(Duration.ofMinutes(3))))
                .when(flow)
                .resolve(any());

        job(new TickingClock(now)).recover();

        verify(flow).resolve(first);
        verify(flow).resolve(second);
        verify(flow, never()).resolve(third);
    }

    private InterbankTransferRecoveryJob job() {
        return job(Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private InterbankTransferRecoveryJob job(Clock clock) {
        InterbankRecoveryProperties properties =
                new InterbankRecoveryProperties(Duration.ofMinutes(1), Duration.ofMinutes(11), Duration.ofMinutes(30));
        return new InterbankTransferRecoveryJob(store, flow, properties, errorReporter, clock);
    }

    // resolve 가 시간을 흘려보내는 시계
    private static final class TickingClock extends Clock {

        private final AtomicReference<Instant> now;

        TickingClock(AtomicReference<Instant> now) {
            this.now = now;
        }

        @Override
        public Instant instant() {
            return now.get();
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    private static OpenInterbankTransfer open() {
        return new OpenInterbankTransfer(UUID.randomUUID(), InterbankTransferStatus.UNKNOWN, NOW.minusSeconds(120));
    }
}
