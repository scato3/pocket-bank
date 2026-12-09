package com.pocketbank.channel.client;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;

// 대외계 내부 API(/internal/accounts/{no}/interbank-transfers)
public class InterbankServiceClient extends DownstreamClient {

    InterbankServiceClient(DownstreamProperties.Endpoint endpoint, CircuitBreaker circuitBreaker, Bulkhead bulkhead) {
        super(endpoint, circuitBreaker, bulkhead);
    }
}
