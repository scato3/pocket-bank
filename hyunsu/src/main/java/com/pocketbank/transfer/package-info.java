/**
 * 송금 (transfer) — 계정계와 대외계를 잇는 타행 송금 흐름. 보류(계정계) → 상대 은행 호출(대외계) → 결과 반영(계정계).
 *
 * <ul>
 *   <li>요청 API(채널계), 상태 조회·복구 작업, 이벤트 소비자가 같은 흐름을 쓴다
 *   <li>트랜잭션을 열지 않는다. 각 단계가 계정계에서 따로 커밋하고, 상대 은행은 그 사이 트랜잭션 밖에서 부른다
 * </ul>
 */
@ApplicationModule(
        displayName = "송금 (transfer)",
        allowedDependencies = {"account", "external", "shared"})
package com.pocketbank.transfer;

import org.springframework.modulith.ApplicationModule;
