package com.pocketbank.account.domain;

import java.util.concurrent.CompletableFuture;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

// 거래 이벤트를 Kafka 에 보낸다. 키는 거래 번호라 같은 거래를 다시 보내도 같은 파티션으로 간다
@Component
class TransactionEventSender {

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final JsonMapper jsonMapper;
    private final String topic;

    TransactionEventSender(
            KafkaTemplate<String, String> kafkaTemplate, JsonMapper jsonMapper, TransactionEventProperties properties) {
        this.kafkaTemplate = kafkaTemplate;
        this.jsonMapper = jsonMapper;
        this.topic = properties.topic();
    }

    CompletableFuture<SendResult<String, String>> send(TransactionMessage message) {
        return kafkaTemplate.send(topic, message.transactionId().toString(), jsonMapper.writeValueAsString(message));
    }
}
