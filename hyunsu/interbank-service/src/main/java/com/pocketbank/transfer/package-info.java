/**
 * 송금 (transfer) — 타행 송금 흐름. 송금 건 선점 → 계정계 보류(HTTP) → 상대 은행 호출(대외계) → 계정계 확정·해제(HTTP).
 *
 * <ul>
 *   <li>송금 건(상태·멱등키)은 이 서비스의 DB 에만 있다. 돈(잔액·보류)은 계정계에만 있다. 둘은 보류 번호 = 송금 건 번호로 잇는다
 *   <li>송금 흐름은 트랜잭션을 열지 않는다. 송금 건은 짧은 트랜잭션으로 따로 커밋하고, 계정계·상대 은행은 그 사이 트랜잭션 밖에서 부른다
 *   <li>정산 대사: 상대 은행의 하루치 정산 파일을 이 서비스의 송금 건과 맞춰 다른 것을 기록·알린다(Spring Batch)
 * </ul>
 */
@ApplicationModule(
        displayName = "송금 (transfer)",
        allowedDependencies = {"external", "shared"})
package com.pocketbank.transfer;

import org.springframework.modulith.ApplicationModule;
