package com.triagain.e2e;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.triagain.crew.application.CrewLockProperties.LockStrategy;

/** PESSIMISTIC 전략(E2E 기본 프로필)의 가입 상태 실DB E2E — 저장 뒤 closeJoinIfFull이 마지막 자리에서 닫는다 */
class CrewJoinStatusPessimisticE2eTest extends CrewJoinStatusE2eSupport {

	@Override
	protected LockStrategy expectedStrategy() {
		return LockStrategy.PESSIMISTIC;
	}

	@Test
	@DisplayName("#9-공개 비관 전략에서 마지막 자리에 가입하면 인원이 정원이 되고 CLOSED가 된다")
	void r9_public_lastSeatCloses() {
		joinLastSeat(Route.PUBLIC);
	}

	@Test
	@DisplayName("#9-초대 비관 전략에서 마지막 자리에 초대코드로 가입하면 인원이 정원이 되고 CLOSED가 된다")
	void r9_invite_lastSeatCloses() {
		joinLastSeat(Route.INVITE);
	}
}
