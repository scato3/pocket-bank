package com.pocketbank.fakebank;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

// 상대 은행 규격: 송금(같은 요청 번호는 한 번만 처리하고 같은 결과), 조회(없으면 404 NOT_FOUND), 처리 마감, 정산 파일
// 처리 결과는 메모리에만 둔다. 다시 띄우면 지워져 그 전 송금은 조회에서 NOT_FOUND 가 된다
@RestController
class FakeBankController {

    private static final Logger log = LoggerFactory.getLogger(FakeBankController.class);
    // 함정: 정산일은 요청의 requestedAt 을 한국 날짜로 자른 날이다. 은행 앱도 같은 기준으로 자기 송금을 모아야 맞는다
    private static final ZoneId SETTLEMENT_ZONE = ZoneId.of("Asia/Seoul");
    private static final MediaType TEXT_CSV = new MediaType("text", "csv");

    private final Map<String, Processed> processed = new ConcurrentHashMap<>();
    private final FakeBankProperties properties;
    private final Clock clock;
    private final Instant startedAt;

    FakeBankController(FakeBankProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
        this.startedAt = Instant.now(clock);
    }

    @PostMapping("/transfers")
    BankResponse transfer(@RequestBody BankRequest request) throws InterruptedException {
        String status = processed
                .computeIfAbsent(
                        request.requestId(),
                        id -> new Processed(id, decide(request), request.amount(), request.requestedAt()))
                .status();
        log.info("transfer requestId={} status={}", request.requestId(), status);
        Thread.sleep(properties.responseDelay());
        return new BankResponse(status);
    }

    @GetMapping("/transfers/{requestId}")
    ResponseEntity<BankResponse> inquire(@PathVariable String requestId) {
        Processed transfer = processed.get(requestId);
        if (transfer == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new BankResponse("NOT_FOUND"));
        }
        return ResponseEntity.ok(new BankResponse(transfer.status()));
    }

    // 머리(H, 정산일) · 완료한 송금(D, 요청 번호, 금액) · 꼬리(T, 건수, 합계). 받는 쪽은 꼬리로 파일이 잘리지 않았는지 본다
    // 함정: 그날 마지막 요청도 처리 마감까지는 처리될 수 있어, 그 전에 주면 빠진 파일이 된다
    // 함정: 그날 0시보다 늦게 떴으면 그 전에 받은 송금이 지워졌다. 빈 파일을 주면 거래가 없는 날로 보여 410 으로 가른다
    @GetMapping("/settlements/{date}")
    ResponseEntity<String> settlement(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        Instant dayStart = date.atStartOfDay(SETTLEMENT_ZONE).toInstant();
        Instant dayEnd = date.plusDays(1).atStartOfDay(SETTLEMENT_ZONE).toInstant();
        if (startedAt.isAfter(dayStart)) {
            return ResponseEntity.status(HttpStatus.GONE).contentType(MediaType.TEXT_PLAIN).body("RECORDS_LOST");
        }
        if (Instant.now(clock).isBefore(dayEnd.plus(properties.processingCutoff()))) {
            return ResponseEntity.notFound().build();
        }
        List<Processed> completed = processed.values().stream()
                .filter(transfer -> transfer.status().equals("COMPLETED"))
                .filter(transfer -> LocalDate.ofInstant(transfer.requestedAt(), SETTLEMENT_ZONE).equals(date))
                .sorted(Comparator.comparing(Processed::requestId))
                .toList();
        StringBuilder file = new StringBuilder("H,").append(date).append('\n');
        BigDecimal total = BigDecimal.ZERO;
        for (Processed transfer : completed) {
            file.append("D,").append(transfer.requestId()).append(',').append(transfer.amount().toPlainString())
                    .append('\n');
            total = total.add(transfer.amount());
        }
        file.append("T,").append(completed.size()).append(',').append(total.toPlainString()).append('\n');
        return ResponseEntity.ok().contentType(TEXT_CSV).body(file.toString());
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

    private record Processed(String requestId, String status, BigDecimal amount, Instant requestedAt) {}
}
