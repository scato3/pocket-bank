package com.pocketbank.fakebank;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

// 상대 은행 규격: 송금(같은 요청 번호는 한 번만 처리하고 같은 결과), 조회(없으면 404 NOT_FOUND), 처리 마감
// 처리 결과는 메모리에만 둔다. 다시 띄우면 지워져 그 전 송금은 조회에서 NOT_FOUND 가 된다
@RestController
class FakeBankController {

    private static final Logger log = LoggerFactory.getLogger(FakeBankController.class);

    private final Map<String, String> processed = new ConcurrentHashMap<>();
    private final FakeBankProperties properties;
    private final Clock clock;

    FakeBankController(FakeBankProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    @PostMapping("/transfers")
    BankResponse transfer(@RequestBody BankRequest request) throws InterruptedException {
        String status = processed.computeIfAbsent(request.requestId(), id -> decide(request));
        log.info("transfer requestId={} status={}", request.requestId(), status);
        Thread.sleep(properties.responseDelay());
        return new BankResponse(status);
    }

    @GetMapping("/transfers/{requestId}")
    ResponseEntity<BankResponse> inquire(@PathVariable String requestId) {
        String status = processed.get(requestId);
        if (status == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new BankResponse("NOT_FOUND"));
        }
        return ResponseEntity.ok(new BankResponse(status));
    }

    private String decide(BankRequest request) {
        if (Instant.now(clock).isAfter(request.requestedAt().plus(properties.processingCutoff()))) {
            return "REJECTED";
        }
        if (request.accountNumber().endsWith(properties.rejectSuffix())) {
            return "REJECTED";
        }
        return "COMPLETED";
    }

    record BankRequest(
            String requestId, String bankCode, String accountNumber, BigDecimal amount, Instant requestedAt) {}

    record BankResponse(String status) {}
}
