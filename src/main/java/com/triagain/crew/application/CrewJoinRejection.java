package com.triagain.crew.application;

import com.triagain.common.exception.BusinessException;
import com.triagain.common.exception.ErrorCode;
import com.triagain.crew.domain.model.Crew;
import com.triagain.crew.port.out.CrewRepositoryPort;

/** 조건부 가입 UPDATE가 0행일 때의 거절 사유 판정 — 공개·초대코드 가입이 같은 규칙을 쓴다 */
final class CrewJoinRejection {

	private CrewJoinRejection() {
	}

	/**
	 * 크루를 DB에서 다시 읽어 거절 예외를 만든다 — 첫 조회 객체는 UPDATE 이전의 옛 값이라 쓰지 않는다.
	 * 크루 없음 CR001, 단계 CR003, 기한 CR008, 닫힘 CR027은 던지고, 정원 CR002 또는 그 밖의 경합 CR023은 돌려준다.
	 */
	static BusinessException resolve(CrewRepositoryPort crewRepositoryPort, String crewId) {
		Crew fresh = crewRepositoryPort.findById(crewId)
			.orElseThrow(() -> new BusinessException(ErrorCode.CREW_NOT_FOUND));
		fresh.validateJoinable();
		return new BusinessException(fresh.isFull() ? ErrorCode.CREW_FULL : ErrorCode.CREW_JOIN_CONFLICT);
	}
}
