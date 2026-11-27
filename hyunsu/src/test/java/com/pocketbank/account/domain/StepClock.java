package com.pocketbank.account.domain;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

// 테스트 시계. 평소에는 고정 시각을 돌려주고, thenReturn 으로 넣은 시각이 있으면 읽을 때마다 하나씩 꺼내 그 시각으로 넘어간다
// 한 거래를 처리하는 도중 시간이 흐르는 상황(예: 자정을 넘김)을 만든다. 시계를 몇 번 읽는지가 결과를 바꾼다
final class StepClock extends Clock {

    private final Deque<Instant> next = new ArrayDeque<>();
    private Instant current;

    StepClock(Instant start) {
        this.current = start;
    }

    void thenReturn(Instant... instants) {
        next.addAll(List.of(instants));
    }

    void reset(Instant start) {
        next.clear();
        current = start;
    }

    @Override
    public Instant instant() {
        if (!next.isEmpty()) {
            current = next.poll();
        }
        return current;
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    // Clock 이 요구하는 메서드다. 운영 코드가 시간대를 바꿔 읽어도(clock.withZone) 같은 순서로 시각을 꺼내도록 이 시계에 맡긴다
    @Override
    public Clock withZone(ZoneId zone) {
        StepClock self = this;
        return new Clock() {
            @Override
            public ZoneId getZone() {
                return zone;
            }

            @Override
            public Clock withZone(ZoneId other) {
                return self.withZone(other);
            }

            @Override
            public Instant instant() {
                return self.instant();
            }
        };
    }
}
