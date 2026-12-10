package com.triagain.crew.application.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.BDDMockito.given;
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
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import com.triagain.common.port.out.DeadLetterRepositoryPort;
import com.triagain.common.scheduler.ChunkProcessor;
import com.triagain.crew.domain.model.Crew;
import com.triagain.crew.domain.vo.CrewJoinStatus;
import com.triagain.crew.domain.vo.CrewStatus;
import com.triagain.crew.domain.vo.VerificationType;
import com.triagain.crew.port.out.CrewRepositoryPort;

@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class ActivateRecruitingCrewsSchedulerTest {

	@Mock
	private CrewRepositoryPort crewRepositoryPort;

	@Mock
	private TransactionTemplate transactionTemplate;

	@Mock
	private DeadLetterRepositoryPort deadLetterRepositoryPort;

	private ActivateRecruitingCrewsScheduler scheduler;

	private static final LocalTime DEADLINE_TIME = LocalTime.of(23, 59, 59);

	@BeforeEach
	void setUp() {
		lenient().doAnswer(invocation -> {
			invocation.<Consumer<TransactionStatus>>getArgument(0).accept(null);
			return null;
		}).when(transactionTemplate).executeWithoutResult(any());

		lenient().doAnswer(invocation -> {
			TransactionCallback<?> callback = invocation.getArgument(0);
			return callback.doInTransaction(null);
		}).when(transactionTemplate).execute(any());

		ChunkProcessor chunkProcessor = new ChunkProcessor(transactionTemplate);
		scheduler = new ActivateRecruitingCrewsScheduler(crewRepositoryPort, chunkProcessor, deadLetterRepositoryPort);
	}

	@Test
	@DisplayName("시작일 도래 크루를 기대 상태가 일치할 때 전환한다")
	void recruitingCrew_updatesStatus() {
		// Given
		Crew crew = recruitingCrew("crew-1", LocalDate.of(2026, 3, 1));
		given(crewRepositoryPort.findRecruitingCrewsStartedOnOrBefore(any(LocalDate.class))).willReturn(List.of(crew));
		given(crewRepositoryPort.updateStatusIfUnchanged("crew-1", CrewStatus.RECRUITING, CrewStatus.ACTIVE))
				.willReturn(1);

		// When
		scheduler.activateRecruitingCrews();

		// Then
		verify(crewRepositoryPort).updateStatusIfUnchanged("crew-1", CrewStatus.RECRUITING, CrewStatus.ACTIVE);
		verify(crewRepositoryPort, never()).save(any());
		verify(deadLetterRepositoryPort, never()).save(any());
	}

	@Test
	@DisplayName("대상 크루가 없으면 상태를 갱신하지 않는다")
	void noRecruitingCrews_noUpdate() {
		// Given
		given(crewRepositoryPort.findRecruitingCrewsStartedOnOrBefore(any(LocalDate.class))).willReturn(List.of());

		// When
		scheduler.activateRecruitingCrews();

		// Then
		verify(crewRepositoryPort, never()).updateStatusIfUnchanged(any(), any(), any());
	}

	@Test
	@DisplayName("청크 롤백 후 삭제된 크루는 한 번 스킵하고 최종 실패만 DeadLetter에 기록한다")
	void rollbackThenDeletedCrew_skippedOnce(CapturedOutput output) {
		// Given
		Crew removed = recruitingCrew("crew-1", LocalDate.of(2026, 3, 1));
		Crew failing = recruitingCrew("crew-2", LocalDate.of(2026, 3, 2));
		given(crewRepositoryPort.findRecruitingCrewsStartedOnOrBefore(any(LocalDate.class)))
				.willReturn(List.of(removed, failing));
		given(crewRepositoryPort.updateStatusIfUnchanged("crew-1", CrewStatus.RECRUITING, CrewStatus.ACTIVE))
				.willReturn(1, 0);
		given(crewRepositoryPort.updateStatusIfUnchanged("crew-2", CrewStatus.RECRUITING, CrewStatus.ACTIVE))
				.willThrow(new IllegalStateException("DB error"));

		// When
		scheduler.activateRecruitingCrews();

		// Then
		verify(crewRepositoryPort, times(2))
				.updateStatusIfUnchanged("crew-1", CrewStatus.RECRUITING, CrewStatus.ACTIVE);
		verify(crewRepositoryPort, never()).findById(any());
		verify(deadLetterRepositoryPort).save(argThat(letter -> "crew-2".equals(letter.getTargetId())));
		verify(deadLetterRepositoryPort, times(1)).save(any());
		assertThat(output).contains("전체 2건, 성공 0건, 스킵 1건, 실패 1건");
	}

	// --- 헬퍼 메서드 ---

	private static Crew recruitingCrew(String id, LocalDate startDate) {
		return Crew.of(id, "creator-1", "테스트 크루", "목표",
				"인증 내용", VerificationType.TEXT, 10, 1, CrewStatus.RECRUITING,
				startDate, startDate.plusDays(30), false, "ABC123",
				LocalDateTime.now(), DEADLINE_TIME, null, null, CrewJoinStatus.OPEN, 0L, Collections.emptyList());
	}
}
