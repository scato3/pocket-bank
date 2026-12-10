package com.pocketbank.shared;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.support.LoggingProducerListener;
import org.springframework.kafka.support.ProducerListener;

// Kafka 를 쓰는 서비스에서 전송 실패 로그에 키·본문을 싣지 않는다(어느 거래인지는 보내는 쪽이 따로 남긴다)
// 함정: Boot 기본 리스너는 실패할 때 본문 앞 100자를 ERROR 로 남긴다. 거래 이벤트 본문에는 계좌번호가 있다
@AutoConfiguration(beforeName = "org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration")
@ConditionalOnClass(name = "org.springframework.kafka.support.LoggingProducerListener")
public class KafkaLogSafetyConfig {

    @Bean
    ProducerListener<Object, Object> kafkaProducerListener() {
        LoggingProducerListener<Object, Object> listener = new LoggingProducerListener<>();
        listener.setIncludeContents(false);
        return listener;
    }
}
