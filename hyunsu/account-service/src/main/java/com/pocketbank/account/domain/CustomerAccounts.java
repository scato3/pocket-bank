package com.pocketbank.account.domain;

import com.pocketbank.account.AccountResult;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// 고객과 계좌 주인. 계좌번호로 들어오는 요청은 모두 거래 전에 주인을 확인한다
@Component
public class CustomerAccounts {

    private final AccountRepository accountRepository;

    CustomerAccounts(AccountRepository accountRepository) {
        this.accountRepository = accountRepository;
    }

    // 남의 계좌도 없는 계좌와 같은 404 다. 다르게 답하면 남의 계좌번호가 있는지 캐낼 수 있다
    // 잠그지 않고 확인해도 된다. 주인은 개설 뒤 바뀌지 않는다(엔티티 updatable = false, 앱 계정 UPDATE 권한 없음)
    @Transactional(readOnly = true)
    public void requireOwner(UUID customerId, String accountNumber) {
        if (!accountRepository.existsByAccountNumberAndOwnerId(accountNumber, customerId)) {
            throw new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND);
        }
    }

    @Transactional(readOnly = true)
    public List<AccountResult> findAll(UUID customerId) {
        return accountRepository.findByOwnerIdOrderById(customerId).stream()
                .map(AccountService::toResult)
                .toList();
    }
}
