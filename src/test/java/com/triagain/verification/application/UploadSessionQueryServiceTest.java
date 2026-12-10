package com.triagain.verification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

import java.time.LocalDateTime;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.triagain.common.exception.BusinessException;
import com.triagain.common.exception.ErrorCode;
import com.triagain.verification.domain.model.UploadSession;
import com.triagain.verification.domain.vo.UploadSessionStatus;
import com.triagain.verification.port.out.UploadSessionRepositoryPort;

@ExtendWith(MockitoExtension.class)
class UploadSessionQueryServiceTest {

	@Mock
	private UploadSessionRepositoryPort repository;

	@InjectMocks
	private UploadSessionQueryService service;

	@ParameterizedTest
	@EnumSource(UploadSessionStatus.class)
	@DisplayName("본인 소유 세션을 조회하면 저장된 상태를 반환한다")
	void owned_session_returns_stored_status(UploadSessionStatus status) {
		// Given
		LocalDateTime now = LocalDateTime.now();
		UploadSession session = UploadSession.of(
				1L, "owner", "crew", "photo.jpg", "image/jpeg", status, now, now);
		given(repository.findByIdAndUserId(1L, "owner")).willReturn(Optional.of(session));

		// When
		UploadSessionStatus result = service.getOwnedStatusOrThrow(1L, "owner");

		// Then
		assertThat(result).isEqualTo(status);
	}

	@Test
	@DisplayName("요청자가 소유한 세션이 조회되지 않으면 V004를 반환한다")
	void unavailable_owned_session_returns_v004() {
		// Given
		given(repository.findByIdAndUserId(1L, "requester")).willReturn(Optional.empty());

		// When & Then
		assertThatThrownBy(() -> service.getOwnedStatusOrThrow(1L, "requester"))
				.isInstanceOfSatisfying(BusinessException.class,
						error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.UPLOAD_SESSION_NOT_FOUND));
	}
}
