package com.pocketbank.account.domain;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(TransactionEventProperties.class)
class TransactionEventConfig {

    // 로컬·테스트용으로 앱이 토픽을 만든다. 운영에서는 브로커 쪽에서 미리 만든다(파티션·복제 수)
    @Bean
    NewTopic transactionPostedTopic(TransactionEventProperties properties) {
        return TopicBuilder.name(properties.topic()).partitions(3).build();
    }
}
