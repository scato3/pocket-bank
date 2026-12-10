package com.pocketbank.account.domain;

import com.pocketbank.shared.ApiResponse;
import com.pocketbank.shared.ServiceClients;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

// 알림 서비스가 받은 거래 번호를 묻는다(누락 대사용)
@Component
class NotificationReceipts {

    private static final ParameterizedTypeReference<ApiResponse<Received>> RECEIVED =
            new ParameterizedTypeReference<>() {};

    private final RestClient restClient;

    NotificationReceipts(TransactionEventProperties properties) {
        TransactionEventProperties.Endpoint endpoint = properties.notificationService();
        this.restClient = ServiceClients.create(endpoint.baseUrl(), endpoint.connectTimeout(), endpoint.readTimeout());
    }

    Set<UUID> received(List<UUID> transactionIds) {
        Set<UUID> received = new HashSet<>();
        for (int from = 0; from < transactionIds.size(); from += TransactionMessages.CHUNK) {
            List<UUID> chunk =
                    transactionIds.subList(from, Math.min(from + TransactionMessages.CHUNK, transactionIds.size()));
            received.addAll(ServiceClients.data(restClient
                            .post()
                            .uri("/internal/notifications/received")
                            .body(new Received(new ArrayList<>(chunk)))
                            .retrieve()
                            .body(RECEIVED))
                    .transactionIds());
        }
        return received;
    }

    private record Received(List<UUID> transactionIds) {}
}
