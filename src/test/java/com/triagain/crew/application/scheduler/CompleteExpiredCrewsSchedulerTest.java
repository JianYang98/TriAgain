package com.triagain.crew.application.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import com.triagain.common.port.out.DeadLetterRepositoryPort;
import com.triagain.common.scheduler.ChunkProcessor;
import com.triagain.crew.domain.model.Challenge;
import com.triagain.crew.domain.model.Crew;
import com.triagain.crew.domain.vo.ChallengeStatus;
import com.triagain.crew.domain.vo.CrewJoinStatus;
import com.triagain.crew.domain.vo.CrewStatus;
import com.triagain.crew.domain.vo.VerificationType;
import com.triagain.crew.port.out.ChallengeRepositoryPort;
import com.triagain.crew.port.out.CrewRepositoryPort;

@ExtendWith(MockitoExtension.class)
class CompleteExpiredCrewsSchedulerTest {

	@Mock
	private CrewRepositoryPort crewRepositoryPort;

	@Mock
	private ChallengeRepositoryPort challengeRepositoryPort;

	@Mock
	private TransactionTemplate transactionTemplate;

	@Mock
	private DeadLetterRepositoryPort deadLetterRepositoryPort;

	private CompleteExpiredCrewsScheduler scheduler;

	private static final LocalTime DEADLINE_TIME = LocalTime.of(23, 59, 59);

	@BeforeEach
	void setUp() {
		lenient().doAnswer(invocation -> {
			invocation.<Consumer<TransactionStatus>>getArgument(0).accept(null);
			return null;
		}).when(transactionTemplate).executeWithoutResult(any());

		lenient().doAnswer(invocation -> {
			org.springframework.transaction.support.TransactionCallback<?> callback = invocation.getArgument(0);
			return callback.doInTransaction(null);
		}).when(transactionTemplate).execute(any());

		ChunkProcessor chunkProcessor = new ChunkProcessor(transactionTemplate);
		scheduler = new CompleteExpiredCrewsScheduler(crewRepositoryPort, challengeRepositoryPort, chunkProcessor,
				deadLetterRepositoryPort);
	}

	@Test
	@DisplayName("만료 크루 없으면 save 호출 없음")
	void noExpiredCrews_noSave() {
		// Given
		given(crewRepositoryPort.findActiveCrewsEndedBefore(any(LocalDate.class)))
				.willReturn(Collections.emptyList());

		// When
		scheduler.completeExpiredCrews();

		// Then
		verify(crewRepositoryPort, never()).updateStatusIfUnchanged(any(), any(), any());
		verify(challengeRepositoryPort, never()).findAllByCrewIdAndStatusWithLock(any(), any());
	}

	@Test
	@DisplayName("만료 크루 → COMPLETED + IN_PROGRESS 챌린지 ENDED")
	void expiredCrew_completedAndChallengesEnded() {
		// Given
		Crew crew = activeCrew("crew-1", LocalDate.of(2026, 2, 1), LocalDate.of(2026, 2, 28));

		Challenge remaining1 = Challenge.of("CHAL-1", "user-1", "crew-1", 1, 3, 1,
				ChallengeStatus.IN_PROGRESS, LocalDate.of(2026, 2, 27),
				LocalDateTime.of(2026, 3, 2, 23, 59, 59), LocalDateTime.now());
		Challenge remaining2 = Challenge.of("CHAL-2", "user-2", "crew-1", 2, 3, 0,
				ChallengeStatus.IN_PROGRESS, LocalDate.of(2026, 2, 28),
				LocalDateTime.of(2026, 3, 3, 23, 59, 59), LocalDateTime.now());

		given(crewRepositoryPort.findActiveCrewsEndedBefore(any(LocalDate.class)))
				.willReturn(List.of(crew));
		given(challengeRepositoryPort.findAllByCrewIdAndStatusWithLock("crew-1", ChallengeStatus.IN_PROGRESS))
				.willReturn(List.of(remaining1, remaining2));
		given(challengeRepositoryPort.save(any())).willAnswer(inv -> inv.getArgument(0));
		given(crewRepositoryPort.updateStatusIfUnchanged("crew-1", CrewStatus.ACTIVE, CrewStatus.COMPLETED))
				.willReturn(1);

		// When
		scheduler.completeExpiredCrews();

		// Then — 챌린지 2건 ENDED + 크루 COMPLETED + 단계 변경 뒤 가입 상태 CLOSED
		assertThat(remaining1.getStatus()).isEqualTo(ChallengeStatus.ENDED);
		assertThat(remaining2.getStatus()).isEqualTo(ChallengeStatus.ENDED);

		verify(challengeRepositoryPort, times(2)).save(any());
		InOrder order = inOrder(crewRepositoryPort);
		order.verify(crewRepositoryPort).updateStatusIfUnchanged("crew-1", CrewStatus.ACTIVE, CrewStatus.COMPLETED);
		order.verify(crewRepositoryPort).updateJoinStatus("crew-1", CrewJoinStatus.CLOSED);
	}

	@Test
	@DisplayName("IN_PROGRESS 챌린지 없는 크루도 COMPLETED 전환 정상")
	void noChallengesRemaining_crewStillCompleted() {
		// Given
		Crew crew = activeCrew("crew-1", LocalDate.of(2026, 2, 1), LocalDate.of(2026, 2, 28));

		given(crewRepositoryPort.findActiveCrewsEndedBefore(any(LocalDate.class)))
				.willReturn(List.of(crew));
		given(challengeRepositoryPort.findAllByCrewIdAndStatusWithLock("crew-1", ChallengeStatus.IN_PROGRESS))
				.willReturn(Collections.emptyList());
		given(crewRepositoryPort.updateStatusIfUnchanged("crew-1", CrewStatus.ACTIVE, CrewStatus.COMPLETED))
				.willReturn(1);

		// When
		scheduler.completeExpiredCrews();

		// Then — 챌린지 save 없음, 크루만 COMPLETED
		verify(challengeRepositoryPort, never()).save(any());
		verify(crewRepositoryPort).updateStatusIfUnchanged("crew-1", CrewStatus.ACTIVE, CrewStatus.COMPLETED);
	}

	@Test
	@DisplayName("크루 상태 갱신이 0행이면 진행 중 챌린지를 저장하지 않고 가입 상태도 바꾸지 않는다")
	void skippedCrew_leavesChallengesUntouched() {
		// Given
		Crew crew = activeCrew("crew-1", LocalDate.of(2026, 2, 1), LocalDate.of(2026, 2, 28));
		Challenge remaining = Challenge.of("CHAL-1", "user-1", "crew-1", 1, 3, 1,
				ChallengeStatus.IN_PROGRESS, LocalDate.of(2026, 2, 27),
				LocalDateTime.of(2026, 3, 2, 23, 59, 59), LocalDateTime.now());
		given(crewRepositoryPort.findActiveCrewsEndedBefore(any(LocalDate.class))).willReturn(List.of(crew));
		given(challengeRepositoryPort.findAllByCrewIdAndStatusWithLock("crew-1", ChallengeStatus.IN_PROGRESS))
				.willReturn(List.of(remaining));

		// When
		scheduler.completeExpiredCrews();

		// Then
		assertThat(remaining.getStatus()).isEqualTo(ChallengeStatus.IN_PROGRESS);
		verify(challengeRepositoryPort, never()).save(any());
		verify(crewRepositoryPort, never()).updateJoinStatus(any(), any());
		verify(deadLetterRepositoryPort, never()).save(any());
	}

	@Test
	@DisplayName("잠금 조회가 최종 실패한 크루만 DeadLetter에 기록된다")
	void lockFailure_retriesOtherCrew() {
		// Given
		Crew crew1 = activeCrew("crew-1", LocalDate.of(2026, 2, 1), LocalDate.of(2026, 2, 28));
		Crew crew2 = activeCrew("crew-2", LocalDate.of(2026, 2, 1), LocalDate.of(2026, 2, 28));
		given(crewRepositoryPort.findActiveCrewsEndedBefore(any(LocalDate.class))).willReturn(List.of(crew1, crew2));
		given(challengeRepositoryPort.findAllByCrewIdAndStatusWithLock("crew-1", ChallengeStatus.IN_PROGRESS))
				.willThrow(new IllegalStateException("DB error"));
		given(crewRepositoryPort.updateStatusIfUnchanged("crew-2", CrewStatus.ACTIVE, CrewStatus.COMPLETED))
				.willReturn(1);

		// When
		assertThatCode(() -> scheduler.completeExpiredCrews()).doesNotThrowAnyException();

		// Then
		verify(crewRepositoryPort).updateStatusIfUnchanged("crew-2", CrewStatus.ACTIVE, CrewStatus.COMPLETED);
		verify(deadLetterRepositoryPort).save(any());
	}

	// --- 헬퍼 메서드 ---

	private static Crew activeCrew(String id, LocalDate startDate, LocalDate endDate) {
		return Crew.of(id, "creator-1", "테스트 크루", "목표",
				"인증 내용", VerificationType.TEXT, 10, 1, CrewStatus.ACTIVE,
				startDate, endDate, false, "ABC123",
				LocalDateTime.now(), DEADLINE_TIME, null, null, CrewJoinStatus.OPEN, 0L, Collections.emptyList());
	}
}
