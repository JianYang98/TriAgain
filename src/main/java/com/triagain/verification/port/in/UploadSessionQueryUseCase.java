package com.triagain.verification.port.in;

import java.time.LocalDateTime;
import java.util.Optional;

import com.triagain.verification.domain.vo.UploadSessionStatus;

/** 업로드 세션 조회 — 업로드 완료 확인과 솔로 사진 인증의 세션 검증에 사용 */
public interface UploadSessionQueryUseCase {

	Optional<UploadSessionSnapshot> findByIdAndUserId(Long id, String userId);

	/** 요청자 소유 세션의 상태를 조회한다 — 세션이 없거나 타인 소유이면 V004 */
	UploadSessionStatus getOwnedStatusOrThrow(Long id, String userId);

	record UploadSessionSnapshot(
			Long id,
			String crewId,
			String habitId,
			boolean pending,
			boolean completed,
			LocalDateTime requestedAt,
			String imageKey
	) {
	}
}
