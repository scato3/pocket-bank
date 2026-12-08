package com.pocketbank.channel.client;

// 대외계 내부 API(/internal/accounts/{no}/interbank-transfers)
public class InterbankServiceClient extends DownstreamClient {

    InterbankServiceClient(DownstreamProperties.Endpoint endpoint) {
        super(endpoint);
    }
}
