package com.triagain.crew.application;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.triagain.common.exception.BusinessException;
import com.triagain.common.exception.ErrorCode;
import com.triagain.crew.domain.model.Crew;
import com.triagain.crew.domain.model.CrewMember;
import com.triagain.crew.port.in.ChangeJoinStatusUseCase;
import com.triagain.crew.port.out.CrewRepositoryPort;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class ChangeJoinStatusService implements ChangeJoinStatusUseCase {

	private final CrewRepositoryPort crewRepositoryPort;

	/** 크루 가입 상태 열기·닫기 — 행을 잠근 뒤 크루장·단계·기한·정원을 검사하고 가입 상태만 갱신 */
	@Override
	@Transactional
	public ChangeJoinStatusResult changeJoinStatus(ChangeJoinStatusCommand command) {
		Crew crew = crewRepositoryPort.findByIdWithLock(command.crewId())
				.orElseThrow(() -> new BusinessException(ErrorCode.CREW_NOT_FOUND));

		CrewMember member = crew.findMemberByUserId(command.userId());
		if (!member.isLeader()) {
			throw new BusinessException(ErrorCode.CREW_ACCESS_DENIED);
		}

		crew.validateJoinStatusChange();

		crewRepositoryPort.updateJoinStatus(command.crewId(), command.joinStatus());

		return new ChangeJoinStatusResult(command.crewId(), command.joinStatus());
	}
}
