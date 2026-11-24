package com.pocketbank.account.domain;

import com.pocketbank.account.AccountResult;
import java.time.Clock;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

// 다음 단계에서 계정계 루트의 공개 API(AccountApi)가 부르려고 public 으로 둔다
@Service
public class AccountService {

    private final AccountRepository accountRepository;
    private final Clock clock;

    public AccountService(AccountRepository accountRepository, Clock clock) {
        this.accountRepository = accountRepository;
        this.clock = clock;
    }

    // readOnly 로 두면 nextval·INSERT 가 "read-only transaction" 오류로 실패한다 (AccountServiceTest 가 확인)
    // 시퀀스 번호는 롤백돼도 되돌아가지 않아 계좌번호에 빈칸이 생길 수 있다. 정상이다
    @Transactional
    public AccountResult open(String ownerName) {
        long sequence = accountRepository.nextAccountSequence();
        String accountNumber = AccountNumber.format(sequence);
        Instant now = Instant.now(clock);
        AccountEntity account = AccountEntity.open(accountNumber, ownerName, now);
        AccountEntity saved = accountRepository.save(account);
        return toResult(saved);
    }

    // 엔티티 getter 가 이 패키지 안에서만 보이므로 결과 객체로의 변환은 여기서 한다
    private static AccountResult toResult(AccountEntity account) {
        return new AccountResult(
                account.getAccountNumber(),
                account.getOwnerName(),
                account.getBalance(),
                account.getStatus(),
                account.getOpenedAt());
    }
}
