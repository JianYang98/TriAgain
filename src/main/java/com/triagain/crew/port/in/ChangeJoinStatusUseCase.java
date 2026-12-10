package com.triagain.crew.port.in;

import com.triagain.crew.domain.vo.CrewJoinStatus;

public interface ChangeJoinStatusUseCase {

	/** 크루 가입 상태 열기·닫기 — LEADER만 가능 */
	ChangeJoinStatusResult changeJoinStatus(ChangeJoinStatusCommand command);

	record ChangeJoinStatusCommand(
			String userId,
			String crewId,
			CrewJoinStatus joinStatus
	) {}

	record ChangeJoinStatusResult(
			String crewId,
			CrewJoinStatus joinStatus
	) {}
}
