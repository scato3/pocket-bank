package com.pocketbank.external;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

// 대외계의 정문. 상대 은행(HTTP)에 송금을 보내고 결과를 TransferOutcome 하나로 돌려준다. 예외를 던지지 않는다
// 함정: DB 트랜잭션 안에서 부르지 않는다. 상대가 느리면 그동안 커넥션과 계좌 잠금을 쥐어 풀이 바닥난다
@Component
@EnableConfigurationProperties(ExternalBankProperties.class)
public class ExternalBankApi {

    private static final Logger log = LoggerFactory.getLogger(ExternalBankApi.class);
    private static final String RECORDS_LOST = "RECORDS_LOST";

    private final RestClient restClient;

    ExternalBankApi(ExternalBankProperties properties) {
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.connectTimeout())
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.readTimeout());
        this.restClient = RestClient.builder()
                .baseUrl(properties.baseUrl())
                .requestFactory(requestFactory)
                .build();
    }

    // 계좌번호는 로그에 남기지 않는다. 요청 번호로 찾는다
    public TransferOutcome send(OutboundTransfer transfer) {
        try {
            BankResponse response = restClient
                    .post()
                    .uri("/transfers")
                    .body(new BankRequest(
                            transfer.requestId().toString(),
                            transfer.bankCode(),
                            transfer.accountNumber(),
                            transfer.amount(),
                            transfer.requestedAt()))
                    .retrieve()
                    .body(BankResponse.class);
            TransferOutcome outcome = response == null ? TransferOutcome.UNKNOWN : outcomeOf(response.status());
            log.info("interbank transfer sent requestId={} outcome={}", transfer.requestId(), outcome);
            return outcome;
        } catch (ResourceAccessException e) {
            TransferOutcome outcome = notConnected(e) ? TransferOutcome.NOT_DELIVERED : TransferOutcome.UNKNOWN;
            log.warn("interbank transfer io failure requestId={} outcome={}", transfer.requestId(), outcome, e);
            return outcome;
        } catch (RestClientResponseException e) {
            // 5xx·4xx: 상대가 처리했는지 알 수 없다. 예외 메시지에 응답 본문(계좌번호 등)이 실려 상태 코드만 남긴다
            log.warn("interbank transfer error status requestId={} status={}", transfer.requestId(), e.getStatusCode());
            return TransferOutcome.UNKNOWN;
        } catch (RestClientException e) {
            // 해석 못 한 본문
            log.warn(
                    "interbank transfer unreadable response requestId={} error={}", transfer.requestId(), e.getClass());
            return TransferOutcome.UNKNOWN;
        }
    }

    // 상대 은행에 그 요청 번호의 처리 결과를 묻는다. 예외를 던지지 않는다
    public InquiryOutcome inquire(UUID requestId) {
        try {
            BankResponse response = restClient
                    .get()
                    .uri("/transfers/{requestId}", requestId)
                    .retrieve()
                    .body(BankResponse.class);
            InquiryOutcome outcome = response == null
                    ? InquiryOutcome.UNKNOWN
                    : switch (outcomeOf(response.status())) {
                        case COMPLETED -> InquiryOutcome.COMPLETED;
                        case REJECTED -> InquiryOutcome.REJECTED;
                        case NOT_DELIVERED, UNKNOWN -> InquiryOutcome.UNKNOWN;
                    };
            log.info("interbank transfer inquired requestId={} outcome={}", requestId, outcome);
            return outcome;
        } catch (HttpClientErrorException.NotFound e) {
            // 함정: 경로·주소 설정 오류나 게이트웨이도 404 를 준다. 상대 은행 규격 본문이 있을 때만 "요청 없음"으로 본다
            InquiryOutcome outcome = isBankNotFound(e) ? InquiryOutcome.NOT_FOUND : InquiryOutcome.UNKNOWN;
            log.info("interbank transfer inquired requestId={} outcome={} status=404", requestId, outcome);
            return outcome;
        } catch (RestClientResponseException e) {
            log.warn("interbank inquiry error status requestId={} status={}", requestId, e.getStatusCode());
            return InquiryOutcome.UNKNOWN;
        } catch (RestClientException e) {
            log.warn("interbank inquiry failed requestId={} error={}", requestId, e.getClass());
            return InquiryOutcome.UNKNOWN;
        }
    }

    // 상대 은행의 그날 정산 파일 본문을 target 에 그대로 쓴다. 아직 없거나(404)·maxBytes 를 넘거나·받다 끊기면 예외를 던진다
    // 상대가 그날 기록을 잃었다고 답하면(410 RECORDS_LOST) SettlementRecordsLostException
    // 함정: 예외가 나도 target 에는 받은 데까지 쓰여 있다. 부르는 쪽이 검사하기 전에는 쓰지 않는다
    public void downloadSettlementFile(LocalDate date, long maxBytes, OutputStream target) {
        restClient.get().uri("/settlements/{date}", date).exchange((request, response) -> {
            if (response.getStatusCode().isSameCodeAs(HttpStatus.GONE) && recordsLost(response.getBody())) {
                throw new SettlementRecordsLostException();
            }
            if (!response.getStatusCode().is2xxSuccessful()) {
                throw new IllegalStateException("settlement file unavailable status="
                        + response.getStatusCode().value());
            }
            try (InputStream body = response.getBody()) {
                byte[] buffer = new byte[8192];
                long received = 0;
                for (int read = body.read(buffer); read != -1; read = body.read(buffer)) {
                    received += read;
                    if (received > maxBytes) {
                        throw new IllegalStateException("settlement file larger than " + maxBytes + " bytes");
                    }
                    target.write(buffer, 0, read);
                }
            }
            return null;
        });
        log.info("settlement file downloaded date={}", date);
    }

    // 410 상태만으로는 상대 은행 규격 응답인지 모른다. 규격 본문이 있을 때만 기록을 잃은 것으로 본다(다시 받지 않게 된다)
    private static boolean recordsLost(InputStream body) throws IOException {
        try (body) {
            return RECORDS_LOST.equals(new String(body.readNBytes(RECORDS_LOST.length() + 1), StandardCharsets.UTF_8));
        }
    }

    private static boolean isBankNotFound(HttpClientErrorException.NotFound e) {
        try {
            BankResponse body = e.getResponseBodyAs(BankResponse.class);
            return body != null && "NOT_FOUND".equals(body.status());
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    // 연결이 안 됐으면 요청 바이트가 나가지 않았다. 연결된 뒤 끊기거나 응답을 기다리다 끝나면 모른다
    // 함정: JDK HttpClient 는 ConnectException 밑에 원인을 더 단다. 가장 안쪽 원인만 보면 놓친다
    private static boolean notConnected(ResourceAccessException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException) {
                return true;
            }
        }
        return false;
    }

    private static TransferOutcome outcomeOf(String status) {
        return switch (status) {
            case "COMPLETED" -> TransferOutcome.COMPLETED;
            case "REJECTED" -> TransferOutcome.REJECTED;
            case null, default -> TransferOutcome.UNKNOWN;
        };
    }

    // 상대 은행 HTTP 규격
    private record BankRequest(
            String requestId, String bankCode, String accountNumber, BigDecimal amount, Instant requestedAt) {}

    private record BankResponse(String status) {}
}
