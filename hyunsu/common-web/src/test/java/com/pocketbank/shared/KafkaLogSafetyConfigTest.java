package com.pocketbank.shared;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.kafka.support.ProducerListener;

// Kafka 전송이 실패할 때 남는 로그에 메시지 본문(계좌번호)이 실리지 않는다
@ExtendWith(OutputCaptureExtension.class)
class KafkaLogSafetyConfigTest {

    final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(KafkaAutoConfiguration.class, KafkaLogSafetyConfig.class));

    @Test
    @SuppressWarnings("unchecked")
    void 전송_실패_로그에_본문을_싣지_않는다(CapturedOutput output) {
        runner.run(context -> {
            ProducerListener<Object, Object> listener = context.getBean(ProducerListener.class);

            listener.onError(
                    new ProducerRecord<>("topic", "key", "{\"accountNumber\":\"100-0000000001\"}"),
                    null,
                    new IllegalStateException("broker unavailable"));

            assertThat(output.getAll()).contains("topic").doesNotContain("100-0000000001");
        });
    }
}
