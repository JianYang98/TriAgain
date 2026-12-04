package com.triagain.crew.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.triagain.common.exception.BusinessException;
import com.triagain.common.exception.ErrorCode;
import com.triagain.crew.domain.model.Crew;
import com.triagain.crew.domain.model.CrewMember;
import com.triagain.crew.domain.vo.CrewJoinStatus;
import com.triagain.crew.domain.vo.CrewRole;
import com.triagain.crew.domain.vo.CrewStatus;
import com.triagain.crew.domain.vo.VerificationType;
import com.triagain.crew.port.in.ChangeJoinStatusUseCase.ChangeJoinStatusCommand;
import com.triagain.crew.port.in.ChangeJoinStatusUseCase.ChangeJoinStatusResult;
import com.triagain.crew.port.out.CrewRepositoryPort;

@ExtendWith(MockitoExtension.class)
class ChangeJoinStatusServiceTest {

	private static final LocalDate FAR_FUTURE = LocalDate.now().plusDays(30);

	@Mock
	private CrewRepositoryPort crewRepositoryPort;

	@InjectMocks
	private ChangeJoinStatusService service;

	@Test
	@DisplayName("크루장이 열린 크루를 닫으면 잠금 조회 뒤 가입 상태만 갱신하고 새 값을 돌려준다")
	void leaderCloses_updatesJoinStatusOnly() {
		// Given
		Crew crew = crewOf(CrewStatus.RECRUITING, CrewJoinStatus.OPEN, false, 5, FAR_FUTURE);
		given(crewRepositoryPort.findByIdWithLock("CREW-1")).willReturn(Optional.of(crew));

		// When
		ChangeJoinStatusResult result = service.changeJoinStatus(command("leader-1", CrewJoinStatus.CLOSED));

		// Then
		assertThat(result).isEqualTo(new ChangeJoinStatusResult("CREW-1", CrewJoinStatus.CLOSED));
		verify(crewRepositoryPort).findByIdWithLock("CREW-1");
		verify(crewRepositoryPort).updateJoinStatus("CREW-1", CrewJoinStatus.CLOSED);
		verify(crewRepositoryPort, never()).findById(anyString());
		verify(crewRepositoryPort, never()).save(any());
	}

	@Test
	@DisplayName("크루장이 닫힌 크루를 열면 OPEN으로 갱신한다")
	void leaderOpens_updatesJoinStatus() {
		// Given
		Crew crew = crewOf(CrewStatus.RECRUITING, CrewJoinStatus.CLOSED, false, 5, FAR_FUTURE);
		given(crewRepositoryPort.findByIdWithLock("CREW-1")).willReturn(Optional.of(crew));

		// When
		ChangeJoinStatusResult result = service.changeJoinStatus(command("leader-1", CrewJoinStatus.OPEN));

		// Then
		assertThat(result).isEqualTo(new ChangeJoinStatusResult("CREW-1", CrewJoinStatus.OPEN));
		verify(crewRepositoryPort).updateJoinStatus("CREW-1", CrewJoinStatus.OPEN);
	}

	@ParameterizedTest
	@CsvSource({
		"OPEN, CLOSED",
		"CLOSED, OPEN"
	})
	@DisplayName("진행중이어도 중간가입을 허용하는 크루면 크루장이 열기·닫기를 할 수 있다")
	void leaderChangesJoinStatus_activeWithLateJoin_updates(CrewJoinStatus current, CrewJoinStatus target) {
		// Given
		Crew crew = crewOf(CrewStatus.ACTIVE, current, true, 5, FAR_FUTURE);
		given(crewRepositoryPort.findByIdWithLock("CREW-1")).willReturn(Optional.of(crew));

		// When
		ChangeJoinStatusResult result = service.changeJoinStatus(command("leader-1", target));

		// Then
		assertThat(result).isEqualTo(new ChangeJoinStatusResult("CREW-1", target));
		verify(crewRepositoryPort).updateJoinStatus("CREW-1", target);
	}

	@Test
	@DisplayName("같은 값으로 반복해서 요청해도 매번 성공한다")
	void sameValueRepeated_succeedsEveryTime() {
		// Given — 이미 닫힌 크루
		Crew crew = crewOf(CrewStatus.RECRUITING, CrewJoinStatus.CLOSED, false, 5, FAR_FUTURE);
		given(crewRepositoryPort.findByIdWithLock("CREW-1")).willReturn(Optional.of(crew));

		// When
		ChangeJoinStatusResult first = service.changeJoinStatus(command("leader-1", CrewJoinStatus.CLOSED));
		ChangeJoinStatusResult second = service.changeJoinStatus(command("leader-1", CrewJoinStatus.CLOSED));

		// Then
		assertThat(first).isEqualTo(second);
		assertThat(second.joinStatus()).isEqualTo(CrewJoinStatus.CLOSED);
		verify(crewRepositoryPort, times(2)).updateJoinStatus("CREW-1", CrewJoinStatus.CLOSED);
	}

	@Test
	@DisplayName("크루가 없으면 CREW_NOT_FOUND이고 갱신하지 않는다")
	void crewNotFound_throws() {
		// Given
		given(crewRepositoryPort.findByIdWithLock("CREW-1")).willReturn(Optional.empty());

		// When & Then
		assertRejected(command("leader-1", CrewJoinStatus.CLOSED), ErrorCode.CREW_NOT_FOUND);
	}

	@Test
	@DisplayName("크루 멤버가 아니면 CREW_MEMBER_NOT_FOUND이고 갱신하지 않는다")
	void nonMember_throws() {
		// Given
		Crew crew = crewOf(CrewStatus.RECRUITING, CrewJoinStatus.OPEN, false, 5, FAR_FUTURE);
		given(crewRepositoryPort.findByIdWithLock("CREW-1")).willReturn(Optional.of(crew));

		// When & Then
		assertRejected(command("stranger", CrewJoinStatus.CLOSED), ErrorCode.CREW_MEMBER_NOT_FOUND);
	}

	@Test
	@DisplayName("크루장이 아닌 멤버면 CREW_ACCESS_DENIED이고 갱신하지 않는다")
	void notLeader_throwsAccessDenied() {
		// Given
		Crew crew = crewOf(CrewStatus.RECRUITING, CrewJoinStatus.OPEN, false, 5, FAR_FUTURE);
		given(crewRepositoryPort.findByIdWithLock("CREW-1")).willReturn(Optional.of(crew));

		// When & Then
		assertRejected(command("member-1", CrewJoinStatus.CLOSED), ErrorCode.CREW_ACCESS_DENIED);
	}

	@Test
	@DisplayName("크루장이 아니면 정원이 차 있어도 정원 오류보다 먼저 CREW_ACCESS_DENIED이다")
	void notLeaderOnFullCrew_throwsAccessDeniedFirst() {
		// Given — 정원 2, 인원 2
		Crew crew = crewOf(CrewStatus.RECRUITING, CrewJoinStatus.CLOSED, false, 2, FAR_FUTURE);
		given(crewRepositoryPort.findByIdWithLock("CREW-1")).willReturn(Optional.of(crew));

		// When & Then
		assertRejected(command("member-1", CrewJoinStatus.OPEN), ErrorCode.CREW_ACCESS_DENIED);
	}

	@ParameterizedTest
	@CsvSource({
		"ACTIVE, false, 5, 30, CREW_NOT_RECRUITING",
		"RECRUITING, false, 5, 2, CREW_JOIN_DEADLINE_PASSED",
		"RECRUITING, false, 2, 30, CREW_FULL"
	})
	@DisplayName("단계·기한·정원 조건을 어기면 해당 오류이고 갱신하지 않는다")
	void leaderRequestRejectedByCrewState_doesNotUpdate(CrewStatus status, boolean allowLateJoin,
			int maxMembers, int endInDays, ErrorCode expected) {
		// Given
		Crew crew = crewOf(status, CrewJoinStatus.OPEN, allowLateJoin, maxMembers,
			LocalDate.now().plusDays(endInDays));
		given(crewRepositoryPort.findByIdWithLock("CREW-1")).willReturn(Optional.of(crew));

		// When & Then
		assertRejected(command("leader-1", CrewJoinStatus.CLOSED), expected);
	}

	// --- 헬퍼 ---

	private void assertRejected(ChangeJoinStatusCommand command, ErrorCode expected) {
		assertThatThrownBy(() -> service.changeJoinStatus(command))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode())
				.isEqualTo(expected);
		verify(crewRepositoryPort, never()).updateJoinStatus(anyString(), any());
	}

	private ChangeJoinStatusCommand command(String userId, CrewJoinStatus joinStatus) {
		return new ChangeJoinStatusCommand(userId, "CREW-1", joinStatus);
	}

	/** 크루장 leader-1 + 멤버 member-1, 인원은 항상 2명이다 — maxMembers가 2면 꽉 찬 크루 */
	private Crew crewOf(CrewStatus status, CrewJoinStatus joinStatus, boolean allowLateJoin,
			int maxMembers, LocalDate endDate) {
		CrewMember leader = CrewMember.of("CRMB-1", "leader-1", "CREW-1", CrewRole.LEADER, LocalDateTime.now());
		CrewMember member = CrewMember.of("CRMB-2", "member-1", "CREW-1", CrewRole.MEMBER, LocalDateTime.now());
		return Crew.of("CREW-1", "leader-1", "테스트 크루", "목표", "인증 내용",
				VerificationType.TEXT, maxMembers, 2, status,
				LocalDate.now().plusDays(1), endDate, allowLateJoin,
				"ABC123", LocalDateTime.now(), Crew.DEFAULT_DEADLINE_TIME, null, null,
				joinStatus, 0L, List.of(leader, member));
	}
}
