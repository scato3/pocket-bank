package com.pocketbank.transfer;

import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

// 송금 건 저장소. 메서드마다 짧은 트랜잭션이다. 상대 은행·계정계 호출은 이 바깥(InterbankTransferFlow)에서 한다
// JdbcClient 인 이유: 멱등키 선점의 INSERT … ON CONFLICT DO NOTHING 은 JPQL 로 못 쓴다
@Component
class InterbankTransferStore {

    private static final List<InterbankTransferStatus> AWAITING = List.of(
            InterbankTransferStatus.REQUESTED, InterbankTransferStatus.PENDING, InterbankTransferStatus.UNKNOWN);
    private static final List<InterbankTransferStatus> MANUAL_REVIEW = List.of(InterbankTransferStatus.MANUAL_REVIEW);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HexFormat HEX = HexFormat.of();

    private final InterbankTransferRepository repository;
    private final JdbcClient jdbcClient;
    private final Clock clock;

    InterbankTransferStore(InterbankTransferRepository repository, JdbcClient jdbcClient, Clock clock) {
        this.repository = repository;
        this.jdbcClient = jdbcClient;
        this.clock = clock;
    }

    enum Outcome {
        SUCCEEDED,
        FAILED,
        UNKNOWN
    }

    record Claim(InterbankTransferResult transfer, boolean created) {}

    // 멱등 기록의 요청 내용. 필드 이름·순서가 해시에 들어가 바꾸면 예전 기록과 다른 요청이 된다
    // 고객 id 가 들어 있어 남이 같은 키를 보내면 다른 요청(422)이 된다. 빠지면 남의 송금 상태를 돌려준다
    private record Request(
            UUID customerId, String fromAccountNumber, String toBankCode, String toAccountNumber, String amount) {}

    // 처음 보는 키면 송금 건(REQUESTED)을 만들고, 이미 있으면 그 송금 건을 돌려준다. 같은 키에 다른 내용이면 거부한다
    // 같은 키가 동시에 오면 INSERT 가 앞의 선점 트랜잭션이 끝날 때까지만 기다린다(보류·송금까지 기다리지 않는다)
    // 앞 요청의 보류가 거절돼 송금 건이 지워졌으면 한 번 더 선점한다
    @Transactional
    Claim claim(
            String idempotencyKey,
            UUID customerId,
            String fromAccountNumber,
            String toBankCode,
            String toAccountNumber,
            BigDecimal amount) {
        String requestHash =
                hash(new Request(customerId, fromAccountNumber, toBankCode, toAccountNumber, normalize(amount)));
        for (int attempt = 0; attempt < 2; attempt++) {
            UUID publicId = UUID.randomUUID();
            Instant requestedAt = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
            int inserted = jdbcClient
                    .sql("INSERT INTO interbank_transfers (public_id, idempotency_key, request_hash, customer_id,"
                            + " from_account_number, to_bank_code, to_account_number, status, requested_at)"
                            + " VALUES (:publicId, :key, :hash, :customerId, :from, :bank, :to, 'REQUESTED', :requestedAt)"
                            + " ON CONFLICT (idempotency_key) DO NOTHING")
                    .param("publicId", publicId)
                    .param("key", idempotencyKey)
                    .param("hash", requestHash)
                    .param("customerId", customerId)
                    .param("from", fromAccountNumber)
                    .param("bank", toBankCode)
                    .param("to", toAccountNumber)
                    .param("requestedAt", Timestamp.from(requestedAt))
                    .update();
            if (inserted == 1) {
                return new Claim(
                        new InterbankTransferResult(publicId, InterbankTransferStatus.REQUESTED, null, requestedAt),
                        true);
            }
            Optional<InterbankTransferEntity> existing = repository.findByIdempotencyKey(idempotencyKey);
            if (existing.isPresent()) {
                if (!existing.get().getRequestHash().equals(requestHash)) {
                    throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
                }
                return new Claim(existing.get().toResult(), false);
            }
        }
        throw new IllegalStateException("idempotency key kept disappearing");
    }

    // 보류가 거절된 송금 건을 지운다. 업무 오류는 저장하지 않아 같은 키로 다시 처리할 수 있다
    @Transactional
    void deleteRequested(UUID publicId) {
        jdbcClient
                .sql("DELETE FROM interbank_transfers WHERE public_id = :id AND status = 'REQUESTED'")
                .param("id", publicId)
                .update();
    }

    // REQUESTED 에서 옮긴 쪽만 true. 요청 경로는 true 일 때만 상대 은행에 보내고, 복구 작업은 true 면 아무도 보내지 않았다고 확정한다
    @Transactional
    boolean markPending(UUID publicId, BigDecimal heldAmount) {
        return lock(publicId).markPending(heldAmount);
    }

    // 이미 끝난 송금은 그대로 둔다
    @Transactional
    InterbankTransferResult complete(UUID publicId, Outcome outcome) {
        InterbankTransferEntity transfer = lock(publicId);
        if (transfer.isCompleted()) {
            return transfer.toResult();
        }
        switch (outcome) {
            case SUCCEEDED -> transfer.succeed(Instant.now(clock));
            case FAILED -> transfer.fail(Instant.now(clock));
            case UNKNOWN -> transfer.markUnknown();
        }
        return transfer.toResult();
    }

    // 처음 넘겼을 때만 true
    @Transactional
    boolean markManualReview(UUID publicId) {
        return lock(publicId).markManualReview();
    }

    // 요청한 지 시간이 지났는데 끝나지 않은 송금. 결과를 기다리는 것과 수동 확인을 따로 오래된 순 100건씩
    // 함정: 한 목록으로 오래된 순만 고르면 상대 장애 때 쌓인 수동 확인 100건이 자리를 차지해 새 송금이 영영 조회되지 않는다
    @Transactional(readOnly = true)
    List<OpenInterbankTransfer> findOpen(Instant requestedBefore) {
        return Stream.of(AWAITING, MANUAL_REVIEW)
                .flatMap(statuses ->
                        repository
                                .findTop100ByStatusInAndRequestedAtBeforeOrderByRequestedAt(statuses, requestedBefore)
                                .stream())
                .map(t -> new OpenInterbankTransfer(t.getPublicId(), t.getStatus(), t.getRequestedAt()))
                .toList();
    }

    @Transactional(readOnly = true)
    InterbankTransferResult get(UUID publicId) {
        return repository
                .findByPublicId(publicId)
                .map(InterbankTransferEntity::toResult)
                .orElseThrow(() -> new IllegalStateException("interbank transfer not found: " + publicId));
    }

    // 보류 번호(= 송금 건 번호) 가운데 송금 건이 없거나 이미 끝난 것. 그 보류는 묶여 있으면 안 된다
    @Transactional(readOnly = true)
    List<UUID> findClosedOrMissing(List<UUID> publicIds) {
        Set<UUID> open = repository.findByPublicIdIn(publicIds).stream()
                .filter(t -> !t.isCompleted())
                .map(InterbankTransferEntity::getPublicId)
                .collect(Collectors.toSet());
        return publicIds.stream().filter(id -> !open.contains(id)).toList();
    }

    // 요청한 고객의, 보내는 계좌의 송금만 보여 준다. 아니면 없는 것처럼 답한다
    @Transactional(readOnly = true)
    InterbankTransferResult find(UUID customerId, String accountNumber, UUID publicId) {
        return repository
                .findByPublicId(publicId)
                .filter(t -> customerId.equals(t.getCustomerId()))
                .filter(t -> t.getFromAccountNumber().equals(accountNumber))
                .map(InterbankTransferEntity::toResult)
                .orElseThrow(() -> new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND));
    }

    private InterbankTransferEntity lock(UUID publicId) {
        return repository
                .findForUpdateByPublicId(publicId)
                .orElseThrow(() -> new IllegalStateException("interbank transfer not found: " + publicId));
    }

    // 1000 과 1000.00 이 같은 문자열이 되게 한다. 함정: toPlainString 금지(1E+100000000 이 1억 자가 된다)
    private static String normalize(BigDecimal amount) {
        return amount == null ? null : amount.stripTrailingZeros().toString();
    }

    private static String hash(Record request) {
        try {
            String canonical = "v1:" + JSON.writeValueAsString(request);
            return HEX.formatHex(
                    MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the Java platform", e);
        }
    }
}
