package com.triagain.crew.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
import com.triagain.crew.port.in.JoinCrewByInviteCodeUseCase.JoinByInviteCodeCommand;
import com.triagain.crew.port.out.CrewRepositoryPort;

@ExtendWith(MockitoExtension.class)
class JoinCrewByInviteCodeServiceTest {

	@Mock
	private CrewRepositoryPort crewRepositoryPort;
	@Mock
	private CrewLockProperties lockProperties;
	@Mock
	private TransactionTemplate txTemplate;
	@InjectMocks
	private JoinCrewByInviteCodeService service;

	@ParameterizedTest
	@EnumSource(value = LockStrategy.class, names = {"PESSIMISTIC", "OPTIMISTIC", "CONDITIONAL"})
	@DisplayName("세 DB 전략 모두 초대코드로 비공개 크루에 가입한다")
	void joinPrivateCrew_usesSelectedStrategy(LockStrategy strategy) {
		// Given
		prepareTransaction(strategy);
		Crew crew = privateCrew();
		given(crewRepositoryPort.findByInviteCode("ABC123")).willReturn(Optional.of(crew));
		prepareSuccessfulWrite(strategy, crew);

		// When
		var result = service.joinByInviteCode(command());

		// Then
		assertThat(result.userId()).isEqualTo("member");
		assertThat(result.role()).isEqualTo(CrewRole.MEMBER);
		assertThat(result.currentMembers()).isEqualTo(2);
		verifySelectedWrite(strategy);
	}

	@ParameterizedTest
	@EnumSource(value = LockStrategy.class, names = {"PESSIMISTIC", "OPTIMISTIC", "CONDITIONAL"})
	@DisplayName("세 DB 전략 모두 존재하지 않는 초대코드를 거부한다")
	void invalidInviteCode_preservesError(LockStrategy strategy) {
		// Given
		prepareTransaction(strategy);
		given(crewRepositoryPort.findByInviteCode("ABC123")).willReturn(Optional.empty());

		// When & Then
		assertError(ErrorCode.INVALID_INVITE_CODE);
		verify(crewRepositoryPort, never()).saveMember(any());
		verify(crewRepositoryPort, never()).saveMemberAndFlush(any());
	}

	@Test
	@DisplayName("낙관 충돌 뒤 재시도에서 성공하면 멤버는 한 번만 저장한다")
	void optimisticRetry_savesOnce() {
		// Given
		prepareTransaction(LockStrategy.OPTIMISTIC);
		given(crewRepositoryPort.findByInviteCode("ABC123")).willAnswer(inv -> Optional.of(privateCrew()));
		given(crewRepositoryPort.updateCurrentMembersWithVersion("CREW-1", 2, 0L)).willReturn(0, 1);

		// When
		var result = service.joinByInviteCode(command());

		// Then
		assertThat(result.currentMembers()).isEqualTo(2);
		verify(txTemplate, times(2)).execute(any());
		verify(crewRepositoryPort).saveMember(any());
	}

	@Test
	@DisplayName("낙관 재시도가 소진되면 CR023으로 거부한다")
	void optimisticRetry_exhausted() {
		// Given
		prepareTransaction(LockStrategy.OPTIMISTIC);
		given(crewRepositoryPort.findByInviteCode("ABC123")).willAnswer(inv -> Optional.of(privateCrew()));
		given(crewRepositoryPort.updateCurrentMembersWithVersion("CREW-1", 2, 0L)).willReturn(0);

		// When & Then
		assertError(ErrorCode.CREW_JOIN_CONFLICT);
		verify(txTemplate, times(3)).execute(any());
		verify(crewRepositoryPort, never()).saveMember(any());
	}

	@Test
	@DisplayName("비관 가입은 크루를 저장한 뒤에 가입 마감을 시도한다")
	void pessimisticJoin_closesJoinAfterSave() {
		// Given
		prepareTransaction(LockStrategy.PESSIMISTIC);
		Crew crew = privateCrew();
		given(crewRepositoryPort.findByInviteCode("ABC123")).willReturn(Optional.of(crew));
		given(crewRepositoryPort.findByIdWithLock("CREW-1")).willReturn(Optional.of(crew));

		// When
		service.joinByInviteCode(command());

		// Then — 인원을 먼저 저장해야 마감 UPDATE가 가입 뒤 인원을 본다
		InOrder order = inOrder(crewRepositoryPort);
		order.verify(crewRepositoryPort).save(crew);
		order.verify(crewRepositoryPort).closeJoinIfFull("CREW-1");
	}

	@Test
	@DisplayName("비관 가입에서 잠근 크루가 닫혀 있고 자리가 남았으면 CR027이고 저장·마감 시도를 하지 않는다")
	void pessimisticJoin_closedCrew_throwsClosed() {
		// Given — 첫 조회 크루와 잠가서 읽은 크루는 별도 객체
		prepareTransaction(LockStrategy.PESSIMISTIC);
		given(crewRepositoryPort.findByInviteCode("ABC123")).willReturn(Optional.of(privateCrew()));
		given(crewRepositoryPort.findByIdWithLock("CREW-1")).willReturn(Optional.of(closedPrivateCrewWithRoom()));

		// When & Then
		assertError(ErrorCode.CREW_JOIN_CLOSED);
		verify(crewRepositoryPort, never()).save(any());
		verify(crewRepositoryPort, never()).closeJoinIfFull(any());
	}

	@Test
	@DisplayName("낙관 가입에 성공하면 가입 마감을 시도한다")
	void optimisticJoin_success_triesToCloseJoin() {
		// Given
		prepareTransaction(LockStrategy.OPTIMISTIC);
		given(crewRepositoryPort.findByInviteCode("ABC123")).willReturn(Optional.of(privateCrew()));
		given(crewRepositoryPort.updateCurrentMembersWithVersion("CREW-1", 2, 0L)).willReturn(1);

		// When
		service.joinByInviteCode(command());

		// Then
		verify(crewRepositoryPort).closeJoinIfFull("CREW-1");
	}

	@Test
	@DisplayName("낙관 충돌 뒤 재시도에서 성공하면 성공한 시도에서만 가입 마감을 시도한다")
	void optimisticRetrySuccess_closesJoinOnce() {
		// Given
		prepareTransaction(LockStrategy.OPTIMISTIC);
		given(crewRepositoryPort.findByInviteCode("ABC123")).willAnswer(inv -> Optional.of(privateCrew()));
		given(crewRepositoryPort.updateCurrentMembersWithVersion("CREW-1", 2, 0L)).willReturn(0, 1);

		// When
		service.joinByInviteCode(command());

		// Then
		verify(crewRepositoryPort, times(2)).updateCurrentMembersWithVersion("CREW-1", 2, 0L);
		verify(crewRepositoryPort, times(1)).closeJoinIfFull("CREW-1");
	}

	@Test
	@DisplayName("낙관 재시도가 소진되면 가입 마감을 시도하지 않는다")
	void optimisticRetryExhausted_neverClosesJoin() {
		// Given
		prepareTransaction(LockStrategy.OPTIMISTIC);
		given(crewRepositoryPort.findByInviteCode("ABC123")).willAnswer(inv -> Optional.of(privateCrew()));
		given(crewRepositoryPort.updateCurrentMembersWithVersion("CREW-1", 2, 0L)).willReturn(0);

		// When & Then
		assertError(ErrorCode.CREW_JOIN_CONFLICT);
		verify(crewRepositoryPort, never()).closeJoinIfFull(any());
	}

	@Test
	@DisplayName("낙관 가입에서 조회한 크루가 닫혀 있고 자리가 남았으면 CR027이고 UPDATE·마감 시도를 하지 않는다")
	void optimisticJoin_closedCrew_throwsClosed() {
		// Given
		prepareTransaction(LockStrategy.OPTIMISTIC);
		given(crewRepositoryPort.findByInviteCode("ABC123")).willReturn(Optional.of(closedPrivateCrewWithRoom()));

		// When & Then
		assertError(ErrorCode.CREW_JOIN_CLOSED);
		verify(crewRepositoryPort, never()).updateCurrentMembersWithVersion(any(), anyInt(), any());
		verify(crewRepositoryPort, never()).closeJoinIfFull(any());
	}

	@Test
	@DisplayName("조건부 UPDATE가 0행이고 다시 읽은 크루가 꽉 찼으면 정원 초과로 거부한다")
	void conditionalFull_doesNotSaveMember() {
		// 정원이 찬 크루는 이제 닫혀 있다 — 닫힘이어도 CR027이 아니라 CR002여야 한다
		assertRejectedAfterZeroRows(Optional.of(privateCrewOf(CrewStatus.RECRUITING, CrewJoinStatus.CLOSED,
			false, 5, 5, LocalDate.now().plusDays(1), LocalDate.now().plusDays(30))), ErrorCode.CREW_FULL);
	}

	@Test
	@DisplayName("조회 시 닫혀 있고 자리가 남았으면 UPDATE·저장 없이 CR027로 거절한다")
	void conditionalJoin_closedSnapshot_skipsWrites() {
		// Given
		prepareTransaction(LockStrategy.CONDITIONAL);
		given(crewRepositoryPort.findByInviteCode("ABC123")).willReturn(Optional.of(closedPrivateCrewWithRoom()));

		// When & Then
		assertError(ErrorCode.CREW_JOIN_CLOSED);
		verify(crewRepositoryPort, never()).incrementMembersIfOpen(any());
		verify(crewRepositoryPort, never()).findById(any());
		verify(crewRepositoryPort, never()).saveMemberAndFlush(any());
	}

	@Test
	@DisplayName("UPDATE 0행 뒤 다시 읽은 크루가 없으면 CR001이다 — 초대코드 오류 CR006이 아니다")
	void conditionalZeroRow_crewGone_throwsNotFound() {
		// Given·When·Then — assertRejectedAfterZeroRows가 수행
		assertRejectedAfterZeroRows(Optional.empty(), ErrorCode.CREW_NOT_FOUND);
	}

	@Test
	@DisplayName("UPDATE 0행 뒤 다시 읽은 크루가 가입 불가 단계면 CR003")
	void conditionalZeroRow_stageChanged_throwsNotRecruiting() {
		// Given·When·Then — assertRejectedAfterZeroRows가 수행
		assertRejectedAfterZeroRows(Optional.of(privateCrewOf(CrewStatus.ACTIVE, CrewJoinStatus.OPEN,
			false, 5, 3, LocalDate.now().minusDays(7), LocalDate.now().plusDays(30))),
			ErrorCode.CREW_NOT_RECRUITING);
	}

	@Test
	@DisplayName("UPDATE 0행 뒤 다시 읽은 크루가 가입 기한을 넘겼으면 CR008")
	void conditionalZeroRow_deadlinePassed_throwsDeadline() {
		// Given·When·Then — assertRejectedAfterZeroRows가 수행
		assertRejectedAfterZeroRows(Optional.of(privateCrewOf(CrewStatus.RECRUITING, CrewJoinStatus.OPEN,
			false, 5, 3, LocalDate.now().minusDays(7), LocalDate.now().plusDays(1))),
			ErrorCode.CREW_JOIN_DEADLINE_PASSED);
	}

	@Test
	@DisplayName("UPDATE 0행 뒤 다시 읽은 크루가 닫혀 있고 자리가 남았으면 CR027")
	void conditionalZeroRow_closed_throwsJoinClosed() {
		// Given·When·Then — assertRejectedAfterZeroRows가 수행
		assertRejectedAfterZeroRows(Optional.of(closedPrivateCrewWithRoom()), ErrorCode.CREW_JOIN_CLOSED);
	}

	@Test
	@DisplayName("UPDATE 0행 뒤 다시 읽은 크루가 열린 채 꽉 찼어도 CR002")
	void conditionalZeroRow_openAndFull_throwsFull() {
		// Given·When·Then — assertRejectedAfterZeroRows가 수행
		assertRejectedAfterZeroRows(Optional.of(privateCrewOf(CrewStatus.RECRUITING, CrewJoinStatus.OPEN,
			false, 5, 5, LocalDate.now().plusDays(1), LocalDate.now().plusDays(30))), ErrorCode.CREW_FULL);
	}

	@Test
	@DisplayName("UPDATE 0행인데 다시 읽은 크루에 거절 사유가 없으면 CR023")
	void conditionalZeroRow_noReason_throwsConflict() {
		// Given·When·Then — assertRejectedAfterZeroRows가 수행
		assertRejectedAfterZeroRows(Optional.of(privateCrewOf(CrewStatus.RECRUITING, CrewJoinStatus.OPEN,
			false, 5, 3, LocalDate.now().plusDays(1), LocalDate.now().plusDays(30))), ErrorCode.CREW_JOIN_CONFLICT);
	}

	@Test
	@DisplayName("조건부 멤버 flush의 중복 오류는 기존 CR004를 유지한다")
	void conditionalDuplicate_preservesError() {
		// Given
		prepareTransaction(LockStrategy.CONDITIONAL);
		given(crewRepositoryPort.findByInviteCode("ABC123")).willReturn(Optional.of(privateCrew()));
		given(crewRepositoryPort.incrementMembersIfOpen("CREW-1")).willReturn(1);
		given(crewRepositoryPort.saveMemberAndFlush(any())).willThrow(new DataIntegrityViolationException("duplicate"));

		// When & Then
		assertError(ErrorCode.CREW_ALREADY_JOINED);
	}

	@Test
	@DisplayName("REDIS_ASYNC 초대 가입은 DB 작업 없이 즉시 거부한다")
	void redisAsync_rejectsWithoutDatabaseAccess() {
		// Given
		given(lockProperties.getLockStrategy()).willReturn(LockStrategy.REDIS_ASYNC);

		// When & Then
		assertThatThrownBy(() -> service.joinByInviteCode(command()))
			.isInstanceOf(IllegalStateException.class).hasMessageContaining("REDIS_ASYNC");
		verifyNoInteractions(crewRepositoryPort, txTemplate);
	}

	@Test
	@DisplayName("가입 전략이 null이면 초대 가입도 DB 전략으로 대체하지 않는다")
	void missingStrategy_doesNotFallBack() {
		// Given
		given(lockProperties.getLockStrategy()).willReturn(null);

		// When & Then
		assertThatThrownBy(() -> service.joinByInviteCode(command()))
			.isInstanceOf(NullPointerException.class).hasMessageContaining("lock-strategy");
		verifyNoInteractions(crewRepositoryPort, txTemplate);
	}

	private void prepareTransaction(LockStrategy strategy) {
		given(lockProperties.getLockStrategy()).willReturn(strategy);
		given(txTemplate.execute(any())).willAnswer(invocation -> {
			TransactionCallback<?> callback = invocation.getArgument(0);
			return callback.doInTransaction(null);
		});
		if (strategy == LockStrategy.OPTIMISTIC) {
			given(lockProperties.getMaxRetry()).willReturn(3);
		}
	}

	private void prepareSuccessfulWrite(LockStrategy strategy, Crew crew) {
		switch (strategy) {
			case PESSIMISTIC -> given(crewRepositoryPort.findByIdWithLock("CREW-1")).willReturn(Optional.of(crew));
			case OPTIMISTIC -> given(crewRepositoryPort.updateCurrentMembersWithVersion("CREW-1", 2, 0L)).willReturn(1);
			case CONDITIONAL -> given(crewRepositoryPort.incrementMembersIfOpen("CREW-1")).willReturn(1);
			case REDIS_ASYNC -> throw new AssertionError("DB 전략 테스트에 Redis를 사용할 수 없습니다.");
		}
	}

	private void verifySelectedWrite(LockStrategy strategy) {
		if (strategy == LockStrategy.CONDITIONAL) {
			verify(crewRepositoryPort).saveMemberAndFlush(any());
			verify(crewRepositoryPort, never()).saveMember(any());
		} else {
			verify(crewRepositoryPort).saveMember(any());
			verify(crewRepositoryPort, never()).saveMemberAndFlush(any());
		}
		if (strategy == LockStrategy.PESSIMISTIC) {
			verify(crewRepositoryPort).findByIdWithLock("CREW-1");
			verify(crewRepositoryPort).save(any());
		} else {
			verify(crewRepositoryPort, never()).findByIdWithLock(any());
			verify(crewRepositoryPort, never()).save(any());
		}
	}

	/** 첫 조회용 크루(열림)와 다시 읽은 크루는 별도 객체다 — 같은 객체면 첫 가입 시도가 멤버·인원을 이미 바꿔 놓는다 */
	private void assertRejectedAfterZeroRows(Optional<Crew> reread, ErrorCode expected) {
		prepareTransaction(LockStrategy.CONDITIONAL);
		given(crewRepositoryPort.findByInviteCode("ABC123")).willReturn(Optional.of(privateCrew()));
		given(crewRepositoryPort.incrementMembersIfOpen("CREW-1")).willReturn(0);
		given(crewRepositoryPort.findById("CREW-1")).willReturn(reread);

		assertError(expected);

		verify(crewRepositoryPort).findById("CREW-1");
		verify(crewRepositoryPort, never()).saveMemberAndFlush(any());
	}

	private void assertError(ErrorCode expected) {
		assertThatThrownBy(() -> service.joinByInviteCode(command()))
			.isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(expected);
	}

	private JoinByInviteCodeCommand command() {
		return new JoinByInviteCodeCommand("member", "ABC123");
	}

	private Crew privateCrew() {
		return privateCrewOf(CrewStatus.RECRUITING, CrewJoinStatus.OPEN, false, 5, 1,
			LocalDate.now().plusDays(1), LocalDate.now().plusDays(30));
	}

	/** 닫혀 있고 자리가 남은 크루 — 가입 요청이 첫 조회·재조회에서 만나는 거절 대상 */
	private Crew closedPrivateCrewWithRoom() {
		return privateCrewOf(CrewStatus.RECRUITING, CrewJoinStatus.CLOSED, false, 5, 3,
			LocalDate.now().plusDays(1), LocalDate.now().plusDays(30));
	}

	private Crew privateCrewOf(CrewStatus status, CrewJoinStatus joinStatus, boolean allowLateJoin,
			int maxMembers, int currentMembers, LocalDate startDate, LocalDate endDate) {
		return Crew.of("CREW-1", "leader", "크루", "목표", "인증", VerificationType.TEXT, maxMembers, currentMembers,
			status, startDate, endDate, allowLateJoin,
			"ABC123", LocalDateTime.now(), Crew.DEFAULT_DEADLINE_TIME, null, CrewVisibility.PRIVATE,
			joinStatus, 0L,
			List.of(CrewMember.createLeader("leader", "CREW-1")));
	}
}
