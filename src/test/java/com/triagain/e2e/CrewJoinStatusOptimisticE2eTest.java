package com.triagain.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

import java.util.concurrent.Future;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.triagain.common.exception.ErrorCode;
import com.triagain.crew.application.CrewLockProperties.LockStrategy;
import com.triagain.crew.domain.model.Crew;
import com.triagain.crew.domain.vo.CrewJoinStatus;
import com.triagain.crew.domain.vo.CrewStatus;
import com.triagain.crew.port.out.CrewRepositoryPort;

/** OPTIMISTIC 전략의 가입 상태 실DB E2E — 마지막 자리 자동 닫기, 닫기와 version 갱신 경합 */
@TestPropertySource(properties = "triagain.crew.lock-strategy=OPTIMISTIC")
class CrewJoinStatusOptimisticE2eTest extends CrewJoinStatusE2eSupport {

	@MockitoSpyBean
	private CrewRepositoryPort repository;

	@Override
	protected LockStrategy expectedStrategy() {
		return LockStrategy.OPTIMISTIC;
	}

	@Test
	@DisplayName("#10a-공개 낙관 전략에서 마지막 자리에 가입하면 인원이 정원이 되고 CLOSED가 된다")
	void r10a_public_lastSeatCloses() {
		joinLastSeat(Route.PUBLIC);
	}

	@Test
	@DisplayName("#10a-초대 낙관 전략에서 마지막 자리에 초대코드로 가입하면 인원이 정원이 되고 CLOSED가 된다")
	void r10a_invite_lastSeatCloses() {
		joinLastSeat(Route.INVITE);
	}

	@Test
	@DisplayName("#10b-공개 OPEN 조회 뒤 닫기가 커밋되면 같은 version의 갱신이 0행이 되고, 재시도에서 다시 읽어 CR027이며 인원·멤버십은 그대로다")
	void r10b_public_closedBeforeVersionedUpdate() throws Exception {
		closedBeforeVersionedUpdate(Route.PUBLIC);
	}

	@Test
	@DisplayName("#10b-초대 OPEN 조회 뒤 닫기가 커밋되면 같은 version의 갱신이 0행이 되고, 재시도에서 다시 읽어 CR027이며 인원·멤버십은 그대로다")
	void r10b_invite_closedBeforeVersionedUpdate() throws Exception {
		closedBeforeVersionedUpdate(Route.INVITE);
	}

	private void closedBeforeVersionedUpdate(Route route) throws Exception {
		// Given: 자리가 남은 OPEN 크루. 가입은 OPEN을 읽고 version 갱신의 첫 호출 직전에서 멈춘다
		Crew crew = createCrew(route, CrewStatus.RECRUITING, false, 4, 2);
		String joiner = newUser("joiner");
		Gate gate = new Gate();
		doAnswer(gate::hold).when(repository).updateCurrentMembersWithVersion(eq(crew.getId()), anyInt(), any());
		Future<?> joining = workers.submit(() -> join(route, crew, joiner));

		// When: 멈춘 사이 크루장이 닫고 커밋한다(닫기는 version을 올리지 않는다). 가입은 같은 version으로 실제 갱신을 실행한다
		try {
			get(gate.reached());
			changeJoinStatus(LEADER, crew, CrewJoinStatus.CLOSED);
		} finally {
			gate.resume();
		}

		// Then: 갱신 0행 → 재시도 → 다시 읽은 크루가 닫혀 있어 CR027
		assertThat(rejectedWith(joining)).isEqualTo(ErrorCode.CREW_JOIN_CLOSED);
		assertCrew(crew, 2, CrewJoinStatus.CLOSED);
	}
}
