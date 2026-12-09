package com.pocketbank.channel.client;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import org.junit.jupiter.api.Test;

// 동시 호출 상한의 합이 요청 스레드 수 이상이면 앱을 띄우지 않는다
class DownstreamClientsTest {

    @Test
    void 상한_합이_요청_스레드보다_작으면_통과한다() {
        assertThatCode(() -> DownstreamClients.requireHeadroom(200, bulkhead(100), bulkhead(40)))
                .doesNotThrowAnyException();
    }

    @Test
    void 상한_합이_요청_스레드_이상이면_거부한다() {
        assertThatThrownBy(() -> DownstreamClients.requireHeadroom(200, bulkhead(150), bulkhead(50)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> DownstreamClients.requireHeadroom(100, bulkhead(100), bulkhead(40)))
                .isInstanceOf(IllegalStateException.class);
    }

    private static Bulkhead bulkhead(int maxConcurrentCalls) {
        return Bulkhead.of(
                "b" + maxConcurrentCalls,
                BulkheadConfig.custom().maxConcurrentCalls(maxConcurrentCalls).build());
    }
}
