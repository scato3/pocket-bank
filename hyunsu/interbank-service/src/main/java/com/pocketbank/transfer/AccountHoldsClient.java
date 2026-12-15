package com.pocketbank.transfer;

import com.pocketbank.shared.ApiResponse;
import com.pocketbank.shared.CustomerIdHeader;
import com.pocketbank.shared.ServiceClients;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

// 계정계 보류 API 의 HTTP 구현
@Component
@EnableConfigurationProperties(AccountServiceProperties.class)
class AccountHoldsClient implements AccountHolds {

    private static final ParameterizedTypeReference<ApiResponse<Hold>> HOLD = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<ApiResponse<HeldHolds>> HELD_HOLDS =
            new ParameterizedTypeReference<>() {};

    private final RestClient restClient;

    AccountHoldsClient(AccountServiceProperties properties) {
        this.restClient =
                ServiceClients.create(properties.baseUrl(), properties.connectTimeout(), properties.readTimeout());
    }

    @Override
    public Hold place(UUID holdId, UUID customerId, String accountNumber, BigDecimal amount) {
        return ServiceClients.data(restClient
                .put()
                .uri("/internal/holds/{holdId}", holdId)
                .header(CustomerIdHeader.NAME, customerId.toString())
                .body(new PlaceRequest(accountNumber, amount))
                .retrieve()
                .body(HOLD));
    }

    @Override
    public Hold settle(UUID holdId) {
        return post("/internal/holds/{holdId}/settle", holdId);
    }

    @Override
    public Hold release(UUID holdId) {
        return post("/internal/holds/{holdId}/release", holdId);
    }

    @Override
    public Hold voidHold(UUID holdId) {
        return post("/internal/holds/{holdId}/void", holdId);
    }

    @Override
    public List<UUID> heldBefore(Instant heldBefore) {
        return ServiceClients.data(restClient
                        .get()
                        .uri(uri -> uri.path("/internal/holds")
                                .queryParam("heldBefore", heldBefore)
                                .build())
                        .retrieve()
                        .body(HELD_HOLDS))
                .holdIds();
    }

    private Hold post(String path, UUID holdId) {
        return ServiceClients.data(
                restClient.post().uri(path, holdId).retrieve().body(HOLD));
    }

    private record PlaceRequest(String accountNumber, BigDecimal amount) {}

    private record HeldHolds(List<UUID> holdIds) {}
}
