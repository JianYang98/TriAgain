package com.triagain.crew.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import com.triagain.common.exception.BusinessException;
import com.triagain.common.exception.ErrorCode;
import com.triagain.crew.application.CrewLockProperties.LockStrategy;
import com.triagain.crew.domain.model.Crew;
import com.triagain.crew.domain.model.CrewMember;
import com.triagain.crew.domain.vo.CrewJoinStatus;
import com.triagain.crew.domain.vo.CrewRole;
import com.triagain.crew.domain.vo.CrewStatus;
import com.triagain.crew.domain.vo.CrewVisibility;
import com.triagain.crew.domain.vo.VerificationType;
import com.triagain.crew.port.in.JoinCrewUseCase.JoinCrewCommand;
import com.triagain.crew.port.in.JoinCrewUseCase.JoinCrewResult;
import com.triagain.crew.port.out.CrewJoinRedisPort;
import com.triagain.crew.port.out.CrewJoinRedisPort.Approval;
import com.triagain.crew.port.out.CrewJoinRedisPort.Status;
import com.triagain.crew.port.out.CrewRepositoryPort;

@ExtendWith(MockitoExtension.class)
class JoinCrewServiceTest {

	@Mock
	private CrewRepositoryPort crewRepositoryPort;

	@Mock
	private CrewLockProperties lockProperties;

	@Mock
	private TransactionTemplate txTemplate;

	@InjectMocks
	private JoinCrewService joinCrewService;

	@Nested
	@DisplayName("비관적 락 경로 (PESSIMISTIC)")
	class PessimisticLock {

		@BeforeEach
		void setUp() {
			given(lockProperties.getLockStrategy()).willReturn(LockStrategy.PESSIMISTIC);
			given(txTemplate.execute(any())).willAnswer(invocation -> {
				TransactionCallback<?> cb = invocation.getArgument(0);
				return cb.doInTransaction(null);
			});
		}

		@Test
		@DisplayName("PUBLIC 크루에 정상 가입하면 MEMBER 역할로 등록된다")
		void joinPublicCrew_success() {
			// Given
			Crew crew = publicRecruitingCrew(
				LocalDate.now().plusDays(7),
				LocalDate.now().plusDays(30));
			given(crewRepositoryPort.findByIdWithLock("CREW-001"))
				.willReturn(Optional.of(crew));
			given(crewRepositoryPort.save(any())).willReturn(crew);
			given(crewRepositoryPort.saveMember(any()))
				.willReturn(null);

			JoinCrewCommand command =
				new JoinCrewCommand("user-1", "CREW-001");

			// When
			JoinCrewResult result = joinCrewService.joinCrew(command);

			// Then
			assertThat(result.role()).isEqualTo(CrewRole.MEMBER);
			assertThat(result.userId()).isEqualTo("user-1");
			verify(crewRepositoryPort).findByIdWithLock("CREW-001");
			verify(crewRepositoryPort).saveMember(any());
		}

		@Test
		@DisplayName("PRIVATE 크루에 직접 가입하면 CREW_NOT_PUBLIC 예외")
		void joinPrivateCrew_throwsNotPublic() {
			// Given
			Crew crew = privateRecruitingCrew(
				LocalDate.now().plusDays(7),
				LocalDate.now().plusDays(30));
			given(crewRepositoryPort.findByIdWithLock("CREW-001"))
				.willReturn(Optional.of(crew));

			JoinCrewCommand command =
				new JoinCrewCommand("user-1", "CREW-001");

			// When & Then
			assertThatThrownBy(() ->
				joinCrewService.joinCrew(command))
				.isInstanceOf(BusinessException.class)
				.extracting(e ->
					((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.CREW_NOT_PUBLIC);
		}

		@Test
		@DisplayName("정원 초과 시 CREW_FULL 예외가 발생한다")
		void joinFullCrew_throwsFull() {
			// Given
			Crew crew = publicCrewWithMembers(
				CrewStatus.RECRUITING, 2, 2,
				LocalDate.now().plusDays(7),
				LocalDate.now().plusDays(30));
			given(crewRepositoryPort.findByIdWithLock("CREW-001"))
				.willReturn(Optional.of(crew));

			JoinCrewCommand command =
				new JoinCrewCommand("user-1", "CREW-001");

			// When & Then
			assertThatThrownBy(() ->
				joinCrewService.joinCrew(command))
				.isInstanceOf(BusinessException.class)
				.extracting(e ->
					((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.CREW_FULL);
		}

		@Test
		@DisplayName("이미 참여한 유저가 다시 가입하면 CREW_ALREADY_JOINED")
		void joinAlreadyJoined_throws() {
			// Given
			CrewMember leader = CrewMember.of("CRMB-1", "leader",
				"CREW-001", CrewRole.LEADER, LocalDateTime.now());
			CrewMember existing = CrewMember.of("CRMB-2", "user-1",
				"CREW-001", CrewRole.MEMBER, LocalDateTime.now());
			Crew crew = Crew.of("CREW-001", "leader", "테스트", "목표",
				"인증", VerificationType.TEXT, 10, 2,
				CrewStatus.RECRUITING,
				LocalDate.now().plusDays(1),
				LocalDate.now().plusDays(30), true, "ABC123",
				LocalDateTime.now(), LocalTime.of(23, 59, 59),
				null, CrewVisibility.PUBLIC, CrewJoinStatus.OPEN, 0L,
				List.of(leader, existing));
			given(crewRepositoryPort.findByIdWithLock("CREW-001"))
				.willReturn(Optional.of(crew));

			JoinCrewCommand command =
				new JoinCrewCommand("user-1", "CREW-001");

			// When & Then
			assertThatThrownBy(() ->
				joinCrewService.joinCrew(command))
				.isInstanceOf(BusinessException.class)
				.extracting(e ->
					((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.CREW_ALREADY_JOINED);
		}

		@Test
		@DisplayName("참여 마감일 초과 시 CREW_JOIN_DEADLINE_PASSED")
		void joinCrew_deadlinePassed() {
			// Given — endDate가 내일 → endDate-3 = 이틀 전 → 마감 초과
			LocalDate endDate = LocalDate.now().plusDays(1);
			LocalDate startDate = endDate.minusDays(7);
			Crew crew = publicRecruitingCrew(startDate, endDate);

			given(crewRepositoryPort.findByIdWithLock("CREW-001"))
				.willReturn(Optional.of(crew));

			JoinCrewCommand command =
				new JoinCrewCommand("user-1", "CREW-001");

			// When & Then
			assertThatThrownBy(() ->
				joinCrewService.joinCrew(command))
				.isInstanceOf(BusinessException.class)
				.extracting(e ->
					((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.CREW_JOIN_DEADLINE_PASSED);
		}

		@Test
		@DisplayName("마감일 경계값 — endDate-3일 당일이면 가입 가능")
		void joinCrew_deadlineBoundary_succeeds() {
			// Given — endDate-3 = 오늘 → isAfter false → 통과
			LocalDate endDate = LocalDate.now().plusDays(3);
			LocalDate startDate = endDate.minusDays(7);
			Crew crew = publicRecruitingCrew(startDate, endDate);

			given(crewRepositoryPort.findByIdWithLock("CREW-001"))
				.willReturn(Optional.of(crew));
			given(crewRepositoryPort.save(crew)).willReturn(crew);
			given(crewRepositoryPort.saveMember(any()))
				.willReturn(null);

			JoinCrewCommand command =
				new JoinCrewCommand("user-1", "CREW-001");

			// When & Then
			assertThatCode(() ->
				joinCrewService.joinCrew(command))
				.doesNotThrowAnyException();
		}

		@Test
		@DisplayName("마지막 자리에 가입하면 크루를 저장한 뒤에 가입 마감을 시도한다")
		void joinLastSlot_closesJoinAfterSave() {
			// Given
			Crew crew = publicCrewWithMembers(CrewStatus.RECRUITING, 5, 4,
				LocalDate.now().plusDays(7), LocalDate.now().plusDays(30));
			given(crewRepositoryPort.findByIdWithLock("CREW-001"))
				.willReturn(Optional.of(crew));

			// When
			joinCrewService.joinCrew(new JoinCrewCommand("user-1", "CREW-001"));

			// Then — 인원을 먼저 저장해야 마감 UPDATE가 가입 뒤 인원을 본다
			InOrder order = inOrder(crewRepositoryPort);
			order.verify(crewRepositoryPort).save(crew);
			order.verify(crewRepositoryPort).closeJoinIfFull("CREW-001");
		}

		@Test
		@DisplayName("닫혀 있고 자리가 남은 크루에 가입하면 CREW_JOIN_CLOSED이고 저장과 마감 시도를 하지 않는다")
		void joinClosedCrew_throwsClosed() {
			// Given
			Crew crew = publicCrewOf(CrewStatus.RECRUITING, CrewJoinStatus.CLOSED, true, 5, 3,
				LocalDate.now().plusDays(7), LocalDate.now().plusDays(30));
			given(crewRepositoryPort.findByIdWithLock("CREW-001"))
				.willReturn(Optional.of(crew));

			// When & Then
			assertJoinRejected(ErrorCode.CREW_JOIN_CLOSED);
			verify(crewRepositoryPort, never()).save(any());
			verify(crewRepositoryPort, never()).closeJoinIfFull(anyString());
		}
	}

	@Nested
	@DisplayName("낙관적 락 경로 (OPTIMISTIC)")
	class OptimisticLock {

		@BeforeEach
		void setUp() {
			given(lockProperties.getLockStrategy()).willReturn(LockStrategy.OPTIMISTIC);
			given(lockProperties.getMaxRetry()).willReturn(3);
			given(txTemplate.execute(any())).willAnswer(invocation -> {
				TransactionCallback<?> cb = invocation.getArgument(0);
				return cb.doInTransaction(null);
			});
		}

		@Test
		@DisplayName("version 일치 시 첫 시도에 가입 성공한다")
		void optimisticJoin_firstAttemptSuccess() {
			// Given
			Crew crew = publicRecruitingCrew(
				LocalDate.now().plusDays(7),
				LocalDate.now().plusDays(30));
			given(crewRepositoryPort.findById("CREW-001"))
				.willReturn(Optional.of(crew));
			given(crewRepositoryPort
				.updateCurrentMembersWithVersion(
					"CREW-001", 2, 0L))
				.willReturn(1);
			given(crewRepositoryPort.saveMember(any()))
				.willReturn(null);

			JoinCrewCommand command =
				new JoinCrewCommand("user-1", "CREW-001");

			// When
			JoinCrewResult result = joinCrewService.joinCrew(command);

			// Then
			assertThat(result.role()).isEqualTo(CrewRole.MEMBER);
			assertThat(result.userId()).isEqualTo("user-1");
			assertThat(result.currentMembers()).isEqualTo(2);
			verify(crewRepositoryPort).updateCurrentMembersWithVersion("CREW-001", 2, 0L);
		}

		@Test
		@DisplayName("version 충돌 후 재시도에서 성공한다")
		void optimisticJoin_retrySuccess() {
			// Given — 매 시도마다 fresh crew 반환 (addMember 부작용 회피)
			given(crewRepositoryPort.findById("CREW-001"))
				.willAnswer(inv -> Optional.of(publicRecruitingCrew(
					LocalDate.now().plusDays(7),
					LocalDate.now().plusDays(30))));
			given(crewRepositoryPort
				.updateCurrentMembersWithVersion(
					"CREW-001", 2, 0L))
				.willReturn(0)
				.willReturn(1);
			given(crewRepositoryPort.saveMember(any()))
				.willReturn(null);

			JoinCrewCommand command =
				new JoinCrewCommand("user-1", "CREW-001");

			// When
			JoinCrewResult result = joinCrewService.joinCrew(command);

			// Then
			assertThat(result).isNotNull();
			assertThat(result.userId()).isEqualTo("user-1");
		}

		@Test
		@DisplayName("maxRetry 초과 시 CREW_JOIN_CONFLICT 예외 발생")
		void optimisticJoin_maxRetryExceeded_throwsConflict() {
			// Given — 매 시도마다 fresh crew, 3회 모두 version 충돌
			given(crewRepositoryPort.findById("CREW-001"))
				.willAnswer(inv -> Optional.of(publicRecruitingCrew(
					LocalDate.now().plusDays(7),
					LocalDate.now().plusDays(30))));
			given(crewRepositoryPort
				.updateCurrentMembersWithVersion(
					"CREW-001", 2, 0L))
				.willReturn(0);

			JoinCrewCommand command =
				new JoinCrewCommand("user-1", "CREW-001");

			// When & Then
			assertThatThrownBy(() ->
				joinCrewService.joinCrew(command))
				.isInstanceOf(BusinessException.class)
				.extracting(e ->
					((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.CREW_JOIN_CONFLICT);
		}

		@Test
		@DisplayName("version 일치로 가입에 성공하면 가입 마감을 시도한다")
		void optimisticJoin_success_triesToCloseJoin() {
			// Given
			Crew crew = publicCrewWithMembers(CrewStatus.RECRUITING, 5, 4,
				LocalDate.now().plusDays(7), LocalDate.now().plusDays(30));
			given(crewRepositoryPort.findById("CREW-001")).willReturn(Optional.of(crew));
			given(crewRepositoryPort.updateCurrentMembersWithVersion("CREW-001", 5, 0L)).willReturn(1);

			// When
			joinCrewService.joinCrew(new JoinCrewCommand("user-1", "CREW-001"));

			// Then
			verify(crewRepositoryPort).closeJoinIfFull("CREW-001");
		}

		@Test
		@DisplayName("충돌 뒤 재시도에서 성공하면 성공한 시도에서만 가입 마감을 시도한다")
		void optimisticJoin_retrySuccess_closesJoinOnce() {
			// Given — 매 시도마다 fresh crew 반환
			given(crewRepositoryPort.findById("CREW-001"))
				.willAnswer(inv -> Optional.of(publicCrewWithMembers(CrewStatus.RECRUITING, 5, 4,
					LocalDate.now().plusDays(7), LocalDate.now().plusDays(30))));
			given(crewRepositoryPort.updateCurrentMembersWithVersion("CREW-001", 5, 0L))
				.willReturn(0, 1);

			// When
			joinCrewService.joinCrew(new JoinCrewCommand("user-1", "CREW-001"));

			// Then
			verify(crewRepositoryPort, times(2)).updateCurrentMembersWithVersion("CREW-001", 5, 0L);
			verify(crewRepositoryPort, times(1)).closeJoinIfFull("CREW-001");
		}

		@Test
		@DisplayName("모든 시도가 충돌하면 가입 마감을 시도하지 않는다")
		void optimisticJoin_allAttemptsConflict_neverClosesJoin() {
			// Given
			given(crewRepositoryPort.findById("CREW-001"))
				.willAnswer(inv -> Optional.of(publicCrewWithMembers(CrewStatus.RECRUITING, 5, 4,
					LocalDate.now().plusDays(7), LocalDate.now().plusDays(30))));
			given(crewRepositoryPort.updateCurrentMembersWithVersion("CREW-001", 5, 0L)).willReturn(0);

			// When & Then
			assertJoinRejected(ErrorCode.CREW_JOIN_CONFLICT);
			verify(crewRepositoryPort, never()).closeJoinIfFull(anyString());
		}

		@Test
		@DisplayName("닫혀 있고 자리가 남은 크루는 CREW_JOIN_CLOSED이고 UPDATE·마감 시도를 하지 않는다")
		void optimisticJoin_closedCrew_throwsClosed() {
			// Given
			Crew crew = publicCrewOf(CrewStatus.RECRUITING, CrewJoinStatus.CLOSED, true, 5, 3,
				LocalDate.now().plusDays(7), LocalDate.now().plusDays(30));
			given(crewRepositoryPort.findById("CREW-001")).willReturn(Optional.of(crew));

			// When & Then
			assertJoinRejected(ErrorCode.CREW_JOIN_CLOSED);
			verify(crewRepositoryPort, never()).updateCurrentMembersWithVersion(anyString(), anyInt(), any());
			verify(crewRepositoryPort, never()).closeJoinIfFull(anyString());
		}
	}

	@Nested
	@DisplayName("조건부 원자적 UPDATE 경로 (CONDITIONAL)")
	class ConditionalLock {

		@Test
		@DisplayName("조회 시 매진이면 인원 변경과 UPDATE·저장 없이 거절한다")
		void conditionalJoin_snapshotFull_skipsWrites() {
			Crew crew = publicCrewWithMembers(CrewStatus.RECRUITING, 5, 5,
				LocalDate.now().plusDays(7), LocalDate.now().plusDays(30));
			assertRejectedBeforeWrite(crew, "user-1", ErrorCode.CREW_FULL);
		}

		@Test
		@DisplayName("마지막 빈자리는 사전 검사를 통과하고 조건부 UPDATE로 가입한다")
		void conditionalJoin_lastSlot_stillUsesAtomicUpdate() {
			Crew crew = publicCrewWithMembers(CrewStatus.RECRUITING, 5, 4,
				LocalDate.now().plusDays(7), LocalDate.now().plusDays(30));
			given(crewRepositoryPort.findById("CREW-001")).willReturn(Optional.of(crew));
			given(crewRepositoryPort.incrementMembersIfOpen("CREW-001")).willReturn(1);
			JoinCrewResult result = joinCrewService.joinCrew(new JoinCrewCommand("user-1", "CREW-001"));
			assertThat(result.currentMembers()).isEqualTo(5);
			verify(crewRepositoryPort).incrementMembersIfOpen("CREW-001");
			verify(crewRepositoryPort).saveMemberAndFlush(any());
		}

		@Test
		@DisplayName("매진이어도 기존 상태 오류가 먼저다")
		void conditionalJoin_snapshotFull_preservesStatusPriority() {
			Crew crew = publicCrewWithMembers(CrewStatus.COMPLETED, 5, 5,
				LocalDate.now().plusDays(7), LocalDate.now().plusDays(30));
			assertRejectedBeforeWrite(crew, "user-1", ErrorCode.CREW_NOT_RECRUITING);
		}

		@Test
		@DisplayName("매진이어도 기존 마감 오류가 먼저다")
		void conditionalJoin_snapshotFull_preservesDeadlinePriority() {
			Crew crew = publicCrewWithMembers(CrewStatus.RECRUITING, 5, 5,
				LocalDate.now().minusDays(7), LocalDate.now().plusDays(1));
			assertRejectedBeforeWrite(crew, "user-1", ErrorCode.CREW_JOIN_DEADLINE_PASSED);
		}

		@Test
		@DisplayName("매진이어도 기존 중복 오류가 먼저다")
		void conditionalJoin_snapshotFull_preservesDuplicatePriority() {
			CrewMember member = CrewMember.of("CRMB-1", "user-1", "CREW-001",
				CrewRole.MEMBER, LocalDateTime.now());
			Crew crew = Crew.of("CREW-001", "leader", "테스트", "목표", "인증",
				VerificationType.TEXT, 1, 1, CrewStatus.RECRUITING,
				LocalDate.now().plusDays(7), LocalDate.now().plusDays(30), true,
				"ABC123", LocalDateTime.now(), LocalTime.of(23, 59, 59), null,
				CrewVisibility.PUBLIC, CrewJoinStatus.OPEN, 0L, List.of(member));
			assertRejectedBeforeWrite(crew, "user-1", ErrorCode.CREW_ALREADY_JOINED);
		}

		private void assertRejectedBeforeWrite(Crew crew, String userId, ErrorCode error) {
			int before = crew.getCurrentMembers();
			int memberCount = crew.getMembers().size();
			given(crewRepositoryPort.findById("CREW-001")).willReturn(Optional.of(crew));
			assertThatThrownBy(() -> joinCrewService.joinCrew(new JoinCrewCommand(userId, "CREW-001")))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(error);
			assertThat(crew.getCurrentMembers()).isEqualTo(before);
			assertThat(crew.getMembers()).hasSize(memberCount);
			verify(crewRepositoryPort, never()).incrementMembersIfOpen(anyString());
			verify(crewRepositoryPort, never()).saveMemberAndFlush(any());
		}


		@BeforeEach
		void setUp() {
			given(lockProperties.getLockStrategy()).willReturn(LockStrategy.CONDITIONAL);
			given(txTemplate.execute(any())).willAnswer(invocation -> {
				TransactionCallback<?> cb = invocation.getArgument(0);
				return cb.doInTransaction(null);
			});
		}

		@Test
		@DisplayName("incrementMembersIfOpen이 1을 반환하면 가입에 성공한다")
		void conditionalJoin_success() {
			// Given
			Crew crew = publicRecruitingCrew(
				LocalDate.now().plusDays(7),
				LocalDate.now().plusDays(30));
			given(crewRepositoryPort.findById("CREW-001"))
				.willReturn(Optional.of(crew));
			given(crewRepositoryPort.incrementMembersIfOpen("CREW-001"))
				.willReturn(1);
			given(crewRepositoryPort.saveMemberAndFlush(any()))
				.willReturn(null);

			JoinCrewCommand command =
				new JoinCrewCommand("user-1", "CREW-001");

			// When
			JoinCrewResult result = joinCrewService.joinCrew(command);

			// Then
			assertThat(result.role()).isEqualTo(CrewRole.MEMBER);
			assertThat(result.userId()).isEqualTo("user-1");
			verify(crewRepositoryPort).incrementMembersIfOpen("CREW-001");
			verify(crewRepositoryPort).saveMemberAndFlush(any());
		}

		@Test
		@DisplayName("incrementMembersIfOpen이 0을 반환하고 다시 읽은 크루가 꽉 찼으면 CREW_FULL 예외가 발생한다")
		void conditionalJoin_full() {
			// Given — 첫 조회 크루와 다시 읽은 크루는 별도 객체
			Crew crew = publicRecruitingCrew(
				LocalDate.now().plusDays(7),
				LocalDate.now().plusDays(30));
			Crew rereadCrew = publicCrewWithMembers(CrewStatus.RECRUITING, 5, 5,
				LocalDate.now().plusDays(7), LocalDate.now().plusDays(30));
			given(crewRepositoryPort.findById("CREW-001"))
				.willReturn(Optional.of(crew), Optional.of(rereadCrew));
			given(crewRepositoryPort.incrementMembersIfOpen("CREW-001"))
				.willReturn(0);

			JoinCrewCommand command =
				new JoinCrewCommand("user-1", "CREW-001");

			// When & Then
			assertThatThrownBy(() ->
				joinCrewService.joinCrew(command))
				.isInstanceOf(BusinessException.class)
				.extracting(e ->
					((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.CREW_FULL);
			verify(crewRepositoryPort, never()).saveMemberAndFlush(any());
		}

		@Test
		@DisplayName("조회 시 닫혀 있고 자리가 남았으면 UPDATE·저장 없이 CREW_JOIN_CLOSED로 거절한다")
		void conditionalJoin_closedSnapshot_skipsWrites() {
			Crew crew = publicCrewOf(CrewStatus.RECRUITING, CrewJoinStatus.CLOSED, true, 5, 3,
				LocalDate.now().plusDays(7), LocalDate.now().plusDays(30));
			assertRejectedBeforeWrite(crew, "user-1", ErrorCode.CREW_JOIN_CLOSED);
		}

		@Test
		@DisplayName("UPDATE 0행 뒤 크루를 다시 읽었을 때 없으면 CREW_NOT_FOUND")
		void conditionalZeroRow_crewGone_throwsNotFound() {
			assertRejectedAfterZeroRows(Optional.empty(), ErrorCode.CREW_NOT_FOUND);
		}

		@Test
		@DisplayName("UPDATE 0행 뒤 다시 읽은 크루가 가입 불가 단계면 CREW_NOT_RECRUITING")
		void conditionalZeroRow_stageChanged_throwsNotRecruiting() {
			Crew reread = publicCrewOf(CrewStatus.ACTIVE, CrewJoinStatus.OPEN, false, 5, 3,
				LocalDate.now().minusDays(7), LocalDate.now().plusDays(30));
			assertRejectedAfterZeroRows(Optional.of(reread), ErrorCode.CREW_NOT_RECRUITING);
		}

		@Test
		@DisplayName("UPDATE 0행 뒤 다시 읽은 크루가 가입 기한을 넘겼으면 CREW_JOIN_DEADLINE_PASSED")
		void conditionalZeroRow_deadlinePassed_throwsDeadline() {
			Crew reread = publicCrewOf(CrewStatus.RECRUITING, CrewJoinStatus.OPEN, true, 5, 3,
				LocalDate.now().minusDays(7), LocalDate.now().plusDays(1));
			assertRejectedAfterZeroRows(Optional.of(reread), ErrorCode.CREW_JOIN_DEADLINE_PASSED);
		}

		@Test
		@DisplayName("UPDATE 0행 뒤 다시 읽은 크루가 닫혀 있고 자리가 남았으면 CREW_JOIN_CLOSED")
		void conditionalZeroRow_closed_throwsJoinClosed() {
			Crew reread = publicCrewOf(CrewStatus.RECRUITING, CrewJoinStatus.CLOSED, true, 5, 3,
				LocalDate.now().plusDays(7), LocalDate.now().plusDays(30));
			assertRejectedAfterZeroRows(Optional.of(reread), ErrorCode.CREW_JOIN_CLOSED);
		}

		@Test
		@DisplayName("UPDATE 0행 뒤 다시 읽은 크루가 닫혀 있어도 꽉 찼으면 CREW_FULL")
		void conditionalZeroRow_closedAndFull_throwsFull() {
			Crew reread = publicCrewOf(CrewStatus.RECRUITING, CrewJoinStatus.CLOSED, true, 5, 5,
				LocalDate.now().plusDays(7), LocalDate.now().plusDays(30));
			assertRejectedAfterZeroRows(Optional.of(reread), ErrorCode.CREW_FULL);
		}

		@Test
		@DisplayName("UPDATE 0행인데 다시 읽은 크루에 거절 사유가 없으면 CREW_JOIN_CONFLICT")
		void conditionalZeroRow_noReason_throwsConflict() {
			Crew reread = publicCrewOf(CrewStatus.RECRUITING, CrewJoinStatus.OPEN, true, 5, 3,
				LocalDate.now().plusDays(7), LocalDate.now().plusDays(30));
			assertRejectedAfterZeroRows(Optional.of(reread), ErrorCode.CREW_JOIN_CONFLICT);
		}

		/** 첫 조회용 크루와 다시 읽은 크루는 별도 객체다 — 같은 객체면 첫 가입 시도가 멤버·인원을 이미 바꿔 놓는다 */
		private void assertRejectedAfterZeroRows(Optional<Crew> reread, ErrorCode expected) {
			Crew first = publicRecruitingCrew(LocalDate.now().plusDays(7), LocalDate.now().plusDays(30));
			given(crewRepositoryPort.findById("CREW-001")).willReturn(Optional.of(first), reread);
			given(crewRepositoryPort.incrementMembersIfOpen("CREW-001")).willReturn(0);

			assertJoinRejected(expected);

			verify(crewRepositoryPort, times(2)).findById("CREW-001");
			verify(crewRepositoryPort, never()).saveMemberAndFlush(any());
		}

		@Test
		@DisplayName("saveMemberAndFlush가 DataIntegrityViolationException을 던지면 CREW_ALREADY_JOINED")
		void conditionalJoin_duplicateConcurrent() {
			// ⚠️ U3: mock으로 DataIntegrityViolationException을 throw시키므로
			// flush 누락 버그(plain save)는 여기서는 못 잡음 — 실DB T2(JoinCrewConcurrencyE2eTest)가 필수
			// Given
			Crew crew = publicRecruitingCrew(
				LocalDate.now().plusDays(7),
				LocalDate.now().plusDays(30));
			given(crewRepositoryPort.findById("CREW-001"))
				.willReturn(Optional.of(crew));
			given(crewRepositoryPort.incrementMembersIfOpen("CREW-001"))
				.willReturn(1);
			given(crewRepositoryPort.saveMemberAndFlush(any()))
				.willThrow(new DataIntegrityViolationException("uq_crew_members_crew_id_user_id"));

			JoinCrewCommand command =
				new JoinCrewCommand("user-1", "CREW-001");

			// When & Then
			assertThatThrownBy(() ->
				joinCrewService.joinCrew(command))
				.isInstanceOf(BusinessException.class)
				.extracting(e ->
					((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.CREW_ALREADY_JOINED);
		}

		@Test
		@DisplayName("PRIVATE 크루에 직접 가입하면 CREW_NOT_PUBLIC 예외")
		void conditionalJoin_privateCrew() {
			// Given
			Crew crew = privateRecruitingCrew(
				LocalDate.now().plusDays(7),
				LocalDate.now().plusDays(30));
			given(crewRepositoryPort.findById("CREW-001"))
				.willReturn(Optional.of(crew));

			JoinCrewCommand command =
				new JoinCrewCommand("user-1", "CREW-001");

			// When & Then
			assertThatThrownBy(() ->
				joinCrewService.joinCrew(command))
				.isInstanceOf(BusinessException.class)
				.extracting(e ->
					((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.CREW_NOT_PUBLIC);
		}

		@Test
		@DisplayName("참여 마감일 초과 시 CREW_JOIN_DEADLINE_PASSED")
		void conditionalJoin_deadlinePassed() {
			// Given — endDate가 내일 → endDate-3 = 이틀 전 → 마감 초과
			LocalDate endDate = LocalDate.now().plusDays(1);
			LocalDate startDate = endDate.minusDays(7);
			Crew crew = publicRecruitingCrew(startDate, endDate);
			given(crewRepositoryPort.findById("CREW-001"))
				.willReturn(Optional.of(crew));

			JoinCrewCommand command =
				new JoinCrewCommand("user-1", "CREW-001");

			// When & Then
			assertThatThrownBy(() ->
				joinCrewService.joinCrew(command))
				.isInstanceOf(BusinessException.class)
				.extracting(e ->
					((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.CREW_JOIN_DEADLINE_PASSED);
		}
	}

	@Nested
	@DisplayName("Redis 선착순 승인 경로 (REDIS_ASYNC)")
	class RedisAsync {

		/** UTC 존 Clock — 서비스가 JVM/Clock 존과 무관하게 Asia/Seoul로 변환·밀리초 절삭하는지 본다 */
		private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-09-27T05:05:23.481999Z"), ZoneOffset.UTC);
		private static final OffsetDateTime CONFIRMED_AT = OffsetDateTime.parse("2026-09-27T14:05:23.481+09:00");

		@Mock
		private CrewJoinRedisPort crewJoinRedisPort;

		private JoinCrewService service;

		@BeforeEach
		void setUp() {
			given(lockProperties.getLockStrategy()).willReturn(LockStrategy.REDIS_ASYNC);
			service = new JoinCrewService(crewRepositoryPort, lockProperties, txTemplate, crewJoinRedisPort, CLOCK);
		}

		@Test
		@DisplayName("Redis가 승인하면 DB에 쓰지 않고 Redis 인원과 같은 서울 시각으로 MEMBER 결과를 만든다")
		void approved_returnsRedisCountWithoutDbWrite() {
			// Given
			given(crewRepositoryPort.findById("CREW-001")).willReturn(Optional.of(joinablePublicCrew()));
			given(crewJoinRedisPort.approve("CREW-001", "user-1", CONFIRMED_AT))
				.willReturn(new Approval(Status.JOIN_SUCCESS, 2));

			// When
			JoinCrewResult result = service.joinCrew(new JoinCrewCommand("user-1", "CREW-001"));

			// Then
			assertThat(result).isEqualTo(new JoinCrewResult("user-1", "CREW-001", CrewRole.MEMBER, 2,
				LocalDateTime.parse("2026-09-27T14:05:23.481")));
			verify(crewRepositoryPort).findById("CREW-001");
			verifyNoMoreInteractions(crewRepositoryPort);
			verifyNoInteractions(txTemplate);
		}

		@Test
		@DisplayName("Redis가 중복이라 하면 CR004, 정원 초과라 하면 CR002로 거절한다")
		void businessRejections_mapToExistingCodes() {
			// Given
			given(crewRepositoryPort.findById("CREW-001")).willReturn(Optional.of(joinablePublicCrew()));
			given(crewJoinRedisPort.approve(anyString(), anyString(), any()))
				.willReturn(new Approval(Status.ALREADY_JOINED, 0), new Approval(Status.CREW_FULL, 0));

			// When & Then
			assertErrorCode(ErrorCode.CREW_ALREADY_JOINED);
			assertErrorCode(ErrorCode.CREW_FULL);
			verifyNoInteractions(txTemplate);
		}

		@Test
		@DisplayName("미초기화·상태 불일치는 사용자 오류(IllegalArgumentException)가 아닌 IllegalStateException이다")
		void notInitializedOrInvalidState_isInternalFailure() {
			// Given
			given(crewRepositoryPort.findById("CREW-001")).willReturn(Optional.of(joinablePublicCrew()));
			given(crewJoinRedisPort.approve(anyString(), anyString(), any()))
				.willReturn(new Approval(Status.NOT_INITIALIZED, 0), new Approval(Status.INVALID_STATE, 0));

			// When & Then
			for (String reason : List.of("NOT_INITIALIZED", "INVALID_STATE")) {
				assertThatThrownBy(() -> service.joinCrew(new JoinCrewCommand("user-1", "CREW-001")))
					.isExactlyInstanceOf(IllegalStateException.class)
					.hasMessageContaining(reason);
			}
			verifyNoMoreInteractions(crewRepositoryPort);
			verifyNoInteractions(txTemplate);
		}

		@Test
		@DisplayName("Redis 인프라 예외는 그대로 전파되고 DB 전략으로 fallback하지 않는다")
		void redisFailure_doesNotFallBackToDb() {
			// Given
			given(crewRepositoryPort.findById("CREW-001")).willReturn(Optional.of(joinablePublicCrew()));
			given(crewJoinRedisPort.approve(anyString(), anyString(), any()))
				.willThrow(new IllegalStateException("CONNECTION: crew join Redis unavailable"));

			// When & Then
			assertThatThrownBy(() -> service.joinCrew(new JoinCrewCommand("user-1", "CREW-001")))
				.isExactlyInstanceOf(IllegalStateException.class);
			verify(crewRepositoryPort).findById("CREW-001");
			verifyNoMoreInteractions(crewRepositoryPort);
			verifyNoInteractions(txTemplate);
		}

		@Test
		@DisplayName("크루 없음·비공개·가입 불가 상태·마감 경과는 기존 코드로 거절하고 Redis를 호출하지 않는다")
		void preChecks_rejectBeforeRedis() {
			// Given
			LocalDate today = LocalDate.now();
			given(crewRepositoryPort.findById("CREW-001")).willReturn(
				Optional.empty(),
				Optional.of(privateRecruitingCrew(today.plusDays(7), today.plusDays(30))),
				Optional.of(publicCrewWithMembers(CrewStatus.COMPLETED, 10, 1,
					today.minusDays(30), today.plusDays(30))),
				Optional.of(publicRecruitingCrew(today.plusDays(1), today.plusDays(2))));

			// When & Then
			assertErrorCode(ErrorCode.CREW_NOT_FOUND);
			assertErrorCode(ErrorCode.CREW_NOT_PUBLIC);
			assertErrorCode(ErrorCode.CREW_NOT_RECRUITING);
			assertErrorCode(ErrorCode.CREW_JOIN_DEADLINE_PASSED);
			verifyNoInteractions(crewJoinRedisPort, txTemplate);
		}

		private void assertErrorCode(ErrorCode expected) {
			assertThatThrownBy(() -> service.joinCrew(new JoinCrewCommand("user-1", "CREW-001")))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException)e).getErrorCode())
				.isEqualTo(expected);
		}

		private Crew joinablePublicCrew() {
			return publicRecruitingCrew(LocalDate.now().plusDays(7), LocalDate.now().plusDays(30));
		}
	}

	@Test
	@DisplayName("가입 전략이 null이면 기존 DB 전략으로 대체하지 않는다")
	void missingStrategy_doesNotFallBack() {
		// Given — 설정이 없는 Service 직접 호출
		given(lockProperties.getLockStrategy()).willReturn(null);

		// When & Then
		assertThatThrownBy(() -> joinCrewService.joinCrew(new JoinCrewCommand("user-1", "CREW-001")))
			.isInstanceOf(NullPointerException.class)
			.hasMessageContaining("lock-strategy");
		verifyNoInteractions(crewRepositoryPort, txTemplate);
	}

	// --- 헬퍼 메서드 ---

	private void assertJoinRejected(ErrorCode expected) {
		assertThatThrownBy(() -> joinCrewService.joinCrew(new JoinCrewCommand("user-1", "CREW-001")))
			.isInstanceOf(BusinessException.class)
			.extracting(e -> ((BusinessException) e).getErrorCode())
			.isEqualTo(expected);
	}

	private static Crew publicCrewOf(CrewStatus status, CrewJoinStatus joinStatus, boolean allowLateJoin,
			int maxMembers, int currentMembers, LocalDate startDate, LocalDate endDate) {
		return Crew.of("CREW-001", "creator-1", "테스트 크루", "목표",
			"인증 내용", VerificationType.TEXT,
			maxMembers, currentMembers, status, startDate,
			endDate, allowLateJoin, "ABC123", LocalDateTime.now(),
			LocalTime.of(23, 59, 59), null,
			CrewVisibility.PUBLIC, joinStatus, 0L, Collections.emptyList());
	}

	private static Crew publicRecruitingCrew(
			LocalDate startDate, LocalDate endDate) {
		return Crew.of("CREW-001", "creator-1", "테스트 크루", "목표",
			"인증 내용", VerificationType.TEXT, 10, 1,
			CrewStatus.RECRUITING, startDate, endDate,
			true, "ABC123", LocalDateTime.now(),
			LocalTime.of(23, 59, 59), null,
			CrewVisibility.PUBLIC, CrewJoinStatus.OPEN, 0L, Collections.emptyList());
	}

	private static Crew privateRecruitingCrew(
			LocalDate startDate, LocalDate endDate) {
		return Crew.of("CREW-001", "creator-1", "테스트 크루", "목표",
			"인증 내용", VerificationType.TEXT, 10, 1,
			CrewStatus.RECRUITING, startDate, endDate,
			true, "ABC123", LocalDateTime.now(),
			LocalTime.of(23, 59, 59), null,
			CrewVisibility.PRIVATE, CrewJoinStatus.OPEN, 0L, Collections.emptyList());
	}

	private static Crew publicCrewWithMembers(CrewStatus status,
			int maxMembers, int currentMembers,
			LocalDate startDate, LocalDate endDate) {
		return Crew.of("CREW-001", "creator-1", "테스트 크루", "목표",
			"인증 내용", VerificationType.TEXT,
			maxMembers, currentMembers, status, startDate,
			endDate, true, "ABC123", LocalDateTime.now(),
			LocalTime.of(23, 59, 59), null,
			CrewVisibility.PUBLIC, CrewJoinStatus.OPEN, 0L, Collections.emptyList());
	}
}
