package com.pocketbank.transfer;

import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.TestcontainersConfiguration;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

// 교차 대사의 이쪽 절반: 보류 번호 가운데 송금 건이 없거나 끝난 것을 고른다
@DataJpaTest
@Import({TestcontainersConfiguration.class, InterbankTransferStore.class, InterbankStoreReconciliationTest.Config.class
})
class InterbankStoreReconciliationTest {

    private static final UUID CUSTOMER = UUID.fromString("00000000-0000-0000-0000-00000000c0de");

    @Autowired
    InterbankTransferStore store;

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }
    }

    @Test
    void 끝났거나_없는_송금_건의_번호만_고른다() {
        UUID open = claim();
        UUID failed = claim();
        store.complete(failed, InterbankTransferStore.Outcome.FAILED);
        UUID missing = UUID.randomUUID();

        assertThat(store.findClosedOrMissing(List.of(open, failed, missing))).containsExactly(failed, missing);
    }

    private UUID claim() {
        return store.claim(
                        UUID.randomUUID().toString(),
                        CUSTOMER,
                        "100-0000000001",
                        "088",
                        "100-0000000002",
                        new BigDecimal("700"))
                .transfer()
                .transactionId();
    }
}
