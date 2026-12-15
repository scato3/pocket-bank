package com.pocketbank.account.domain;

import static com.pocketbank.TestCustomers.CUSTOMER;
import static com.pocketbank.TestIdempotencyKeys.newKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.pocketbank.TestAccounts;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.AccountApi;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

// 브로커가 멈춰 발행이 오래 걸려도(메타데이터 대기 등) 이미 커밋된 거래의 응답은 기다리지 않는다
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class TransactionEventSlowBrokerTest {

    @Autowired
    AccountApi accountApi;

    @MockitoBean
    KafkaTemplate<String, String> kafkaTemplate;

    final List<String> createdAccounts = new ArrayList<>();

    @AfterEach
    void 정리() {
        TestAccounts.deleteAll(createdAccounts);
    }

    @Test
    void 발행이_멈춰도_입금은_바로_끝난다() {
        when(kafkaTemplate.send(anyString(), anyString(), anyString())).thenAnswer(call -> {
            Thread.sleep(3000);
            throw new IllegalStateException("broker unavailable");
        });
        when(kafkaTemplate.send(any(org.apache.kafka.clients.producer.ProducerRecord.class)))
                .thenAnswer(call -> {
                    Thread.sleep(3000);
                    throw new IllegalStateException("broker unavailable");
                });
        String account = accountApi.open(newKey(), CUSTOMER, "홍길동").accountNumber();
        createdAccounts.add(account);

        long started = System.nanoTime();
        accountApi.deposit(CUSTOMER, newKey(), account, new BigDecimal("1000"));
        long elapsedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();

        assertThat(elapsedMillis).isLessThan(1000);
    }
}
