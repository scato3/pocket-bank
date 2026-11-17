package com.pocketbank.account.domain;

import java.time.Clock;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

// 계좌 업무 로직: 번호 발급 → 엔티티 생성 → 저장의 순서를 정한다
// 계좌 자신에 대한 규칙(잔액 0, 이름 검사)은 엔티티가 지키고, 서비스는 엔티티 혼자 못 하는 일(DB 시퀀스로 번호 받기, 저장)을 한다
// public 인 이유: 다음 단계에서 계정계 루트 패키지의 공개 API 가 이 서비스를 불러야 해서 (자바 접근 제어는 패키지 단위)
// 그래도 domain 하위 패키지라서 다른 모듈(채널계)이 쓰면 ModularityTest 가 막는다
@Service // 스프링이 이 클래스의 객체를 하나 만들어 관리한다(빈). 필요한 곳에 주입된다
public class AccountService {

    private final AccountRepository accountRepository; // 저장소
    private final Clock clock; // 현재 시각. Instant.now() 를 직접 부르지 않고 주입받는다 (테스트에서 시각을 고정하려고)

    // 생성자 주입: 필드를 final 로 둘 수 있고, 스프링 없이 new 로도 만들 수 있다
    // 생성자가 하나라 @Autowired 를 붙이지 않아도 스프링이 이 생성자로 주입한다
    public AccountService(AccountRepository accountRepository, Clock clock) {
        this.accountRepository = accountRepository;
        this.clock = clock;
    }

    // 계좌를 개설하고 저장한 엔티티를 돌려준다
    // (엔티티는 domain 패키지 밖으로 나가지 않는다. 다른 모듈에 줄 결과 타입은 다음 단계에서 만든다)
    // @Transactional: 번호 발급 → 저장을 하나의 트랜잭션으로 묶는다. 저장이 실패하면 전부 취소된다
    //   읽기 전용(readOnly)이 아닌 쓰기 트랜잭션이다. 시퀀스 번호를 받고 INSERT 를 하니까
    //   (시퀀스 번호는 트랜잭션이 취소돼도 되돌아가지 않는다 → 계좌번호에 빈칸이 생길 수 있고, 그건 정상이다)
    @Transactional
    public AccountEntity open(String ownerName) {
        long sequence = accountRepository.nextAccountSequence(); // DB 시퀀스에서 다음 번호 (동시 요청에도 겹치지 않음)
        String accountNumber = AccountNumber.format(sequence); // 7 → "100-0000000007"
        Instant now = Instant.now(clock); // 주입받은 Clock 의 현재 시각 (운영: 실제 UTC 시각, 테스트: 고정 시각)
        AccountEntity account = AccountEntity.open(accountNumber, ownerName, now); // 개설 규칙은 엔티티가 지킨다
        return accountRepository.save(account); // INSERT. 저장 후 DB 가 만든 id 가 채워진다
    }
}
