package com.pocketbank.account.domain;

import com.pocketbank.account.IdempotencyKey;
import com.pocketbank.account.InterbankTransferOutcome;
import com.pocketbank.account.InterbankTransferRequested;
import com.pocketbank.account.InterbankTransferResult;
import com.pocketbank.account.InterbankTransferStatus;
import com.pocketbank.account.OpenInterbankTransfer;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

// 타행 송금의 계정계 쪽: 보류(요청), 상대 은행 결과 반영, 상태 조회. 상대 은행 호출은 transfer 모듈이 트랜잭션 밖에서 한다
@Service
public class InterbankTransferService {

    private static final List<InterbankTransferStatus> AWAITING =
            List.of(InterbankTransferStatus.PENDING, InterbankTransferStatus.UNKNOWN);
    private static final List<InterbankTransferStatus> MANUAL_REVIEW = List.of(InterbankTransferStatus.MANUAL_REVIEW);

    private final AccountRepository accountRepository;
    private final InterbankTransferRepository interbankTransferRepository;
    private final JournalEntryRepository journalEntryRepository;
    private final DailyTransferLimit dailyTransferLimit;
    private final IdempotencyStore idempotencyStore;
    private final BusinessCalendar businessCalendar;
    private final Clock clock;

    public InterbankTransferService(
            AccountRepository accountRepository,
            InterbankTransferRepository interbankTransferRepository,
            JournalEntryRepository journalEntryRepository,
            DailyTransferLimit dailyTransferLimit,
            IdempotencyStore idempotencyStore,
            BusinessCalendar businessCalendar,
            Clock clock) {
        this.accountRepository = accountRepository;
        this.interbankTransferRepository = interbankTransferRepository;
        this.journalEntryRepository = journalEntryRepository;
        this.dailyTransferLimit = dailyTransferLimit;
        this.idempotencyStore = idempotencyStore;
        this.businessCalendar = businessCalendar;
        this.clock = clock;
    }

    // 멱등 기록의 요청 내용. 필드 이름·순서가 해시에 들어가 바꾸면 예전 기록과 다른 요청이 된다
    private record InterbankTransferRequest(
            String fromAccountNumber, String toBankCode, String toAccountNumber, String amount) {}

    // 타행 송금 1단계: 돈을 보류하고 송금 건(PENDING)을 남긴다. 상대 은행 호출은 이 트랜잭션이 커밋된 뒤에 한다
    // 같은 키로 다시 오면 새로 보류하지 않고 그 송금 건의 지금 상태를 돌려준다
    @Transactional
    public InterbankTransferRequested requestInterbankTransfer(
            IdempotencyKey key,
            String fromAccountNumber,
            String toBankCode,
            String toAccountNumber,
            BigDecimal amount) {
        Optional<UUID> replay = idempotencyStore.claimInterbankTransfer(
                key.value(),
                new InterbankTransferRequest(
                        fromAccountNumber, toBankCode, toAccountNumber, IdempotencyStore.normalizeAmount(amount)));
        if (replay.isPresent()) {
            InterbankTransferEntity transfer = interbankTransferRepository
                    .findByPublicId(replay.get())
                    .orElseThrow(() -> new IllegalStateException("idempotency record points to a missing transfer"));
            return new InterbankTransferRequested(
                    toInterbankResult(transfer, accountRepository.getReferenceById(transfer.getAccountId())), false);
        }
        AccountEntity account = lockAccount(fromAccountNumber);
        BigDecimal won = account.hold(amount);
        Instant requestedAt = Instant.now(clock);
        dailyTransferLimit.check(account.getId(), won, requestedAt);
        InterbankTransferEntity transfer = interbankTransferRepository.save(
                InterbankTransferEntity.request(account.getId(), toBankCode, toAccountNumber, won, requestedAt));
        idempotencyStore.completeInterbankTransfer(key.value(), transfer.getPublicId());
        return new InterbankTransferRequested(toInterbankResult(transfer, account), true);
    }

    // 타행 송금 2단계: 상대 은행 결과를 반영한다. 성공이면 보류 확정 + 전표, 실패면 보류 해제, 모르면 보류 유지
    // 이미 끝난(성공·실패) 송금은 그대로 둔다. 같은 결과가 두 번 와도 보류를 한 번만 확정·해제한다
    // 잠금 순서: 송금 건 → 계좌 → 영업일
    @Transactional
    public InterbankTransferResult completeInterbankTransfer(UUID transactionId, InterbankTransferOutcome outcome) {
        InterbankTransferEntity transfer = interbankTransferRepository
                .findForUpdateByPublicId(transactionId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND));
        if (transfer.isCompleted()) {
            return toInterbankResult(transfer, accountRepository.getReferenceById(transfer.getAccountId()));
        }
        if (outcome == InterbankTransferOutcome.UNKNOWN) {
            transfer.markUnknown();
            return toInterbankResult(transfer, accountRepository.getReferenceById(transfer.getAccountId()));
        }
        AccountEntity account = accountRepository
                .findForUpdateById(transfer.getAccountId())
                .orElseThrow(() -> new IllegalStateException("transfer points to a missing account"));
        Instant now = Instant.now(clock);
        if (outcome == InterbankTransferOutcome.SUCCEEDED) {
            account.settleHold(transfer.getAmount());
            LocalDate accountingDate = businessCalendar.lockCurrentBusinessDate();
            JournalEntryEntity entry = journalEntryRepository.save(
                    JournalEntryEntity.interbankTransfer(account.getId(), transfer.getAmount(), now, accountingDate));
            transfer.succeed(entry.getId(), now);
        } else {
            account.releaseHold(transfer.getAmount());
            transfer.fail(now);
        }
        return toInterbankResult(transfer, account);
    }

    // 요청한 지 시간이 지났는데 끝나지 않은 송금. 결과를 기다리는 것과 수동 확인을 따로 오래된 순 100건씩
    // 함정: 한 목록으로 오래된 순만 고르면 상대 장애 때 쌓인 수동 확인 100건이 자리를 차지해 새 송금이 영영 조회되지 않는다
    @Transactional(readOnly = true)
    public List<OpenInterbankTransfer> findOpenInterbankTransfers(Instant requestedBefore) {
        return Stream.of(AWAITING, MANUAL_REVIEW)
                .flatMap(statuses ->
                        interbankTransferRepository
                                .findTop100ByStatusInAndRequestedAtBeforeOrderByRequestedAt(statuses, requestedBefore)
                                .stream())
                .map(t -> new OpenInterbankTransfer(t.getPublicId(), t.getStatus(), t.getRequestedAt()))
                .toList();
    }

    // 조회해도 결과를 몰라 사람이 확인하게 넘긴다. 보류는 그대로다. 처음 넘겼을 때만 true(이미 끝났거나 넘긴 송금이면 false)
    @Transactional
    public boolean markInterbankTransferForReview(UUID transactionId) {
        InterbankTransferEntity transfer = interbankTransferRepository
                .findForUpdateByPublicId(transactionId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND));
        return transfer.markManualReview();
    }

    // 보내는 계좌의 송금만 보여 준다. 다른 계좌의 송금 번호면 없는 것처럼 답한다
    @Transactional(readOnly = true)
    public InterbankTransferResult interbankTransfer(String accountNumber, UUID transactionId) {
        InterbankTransferEntity transfer = interbankTransferRepository
                .findByPublicId(transactionId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND));
        AccountEntity account = accountRepository.getReferenceById(transfer.getAccountId());
        if (!account.getAccountNumber().equals(accountNumber)) {
            throw new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND);
        }
        return toInterbankResult(transfer, account);
    }

    private static InterbankTransferResult toInterbankResult(InterbankTransferEntity transfer, AccountEntity account) {
        return new InterbankTransferResult(
                transfer.getPublicId(),
                transfer.getStatus(),
                transfer.getAmount(),
                transfer.getRequestedAt(),
                account.getBalance(),
                account.getAvailableBalance());
    }

    private AccountEntity lockAccount(String accountNumber) {
        return accountRepository
                .findForUpdateByAccountNumber(accountNumber)
                .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));
    }
}
