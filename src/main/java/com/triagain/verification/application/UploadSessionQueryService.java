package com.triagain.verification.application;

import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.triagain.common.exception.BusinessException;
import com.triagain.common.exception.ErrorCode;
import com.triagain.verification.domain.model.UploadSession;
import com.triagain.verification.domain.vo.UploadSessionStatus;
import com.triagain.verification.port.in.UploadSessionQueryUseCase;
import com.triagain.verification.port.out.UploadSessionRepositoryPort;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class UploadSessionQueryService implements UploadSessionQueryUseCase {

	private final UploadSessionRepositoryPort uploadSessionRepositoryPort;

	@Override
	@Transactional(readOnly = true)
	public Optional<UploadSessionSnapshot> findByIdAndUserId(Long id, String userId) {
		return uploadSessionRepositoryPort.findByIdAndUserId(id, userId).map(this::toSnapshot);
	}

	/** 요청자 소유 세션의 상태를 읽는다 — 사진 업로드 완료 확인에 사용 */
	@Override
	@Transactional(readOnly = true)
	public UploadSessionStatus getOwnedStatusOrThrow(Long id, String userId) {
		return uploadSessionRepositoryPort.findByIdAndUserId(id, userId)
				.map(UploadSession::getStatus)
				.orElseThrow(() -> new BusinessException(ErrorCode.UPLOAD_SESSION_NOT_FOUND));
	}

	private UploadSessionSnapshot toSnapshot(UploadSession session) {
		return new UploadSessionSnapshot(
				session.getId(),
				session.getCrewId(),
				session.getHabitId(),
				session.isPending(),
				session.isCompleted(),
				session.getRequestedAt(),
				session.getImageKey()
		);
	}
}
