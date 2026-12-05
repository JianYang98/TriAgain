package com.triagain.crew.application.scheduler;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.triagain.common.domain.DeadLetter;
import com.triagain.common.domain.DeadLetterTaskType;
import com.triagain.common.port.out.DeadLetterRepositoryPort;
import com.triagain.common.scheduler.ChunkProcessingResult;
import com.triagain.common.scheduler.ChunkProcessor;
import com.triagain.common.scheduler.FailedItem;
import com.triagain.crew.domain.model.Challenge;
import com.triagain.crew.domain.model.Crew;
import com.triagain.crew.domain.vo.ChallengeStatus;
import com.triagain.crew.domain.vo.CrewJoinStatus;
import com.triagain.crew.domain.vo.CrewStatus;
import com.triagain.crew.port.out.ChallengeRepositoryPort;
import com.triagain.crew.port.out.CrewRepositoryPort;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
@RequiredArgsConstructor
public class CompleteExpiredCrewsScheduler {

	private static final int CHUNK_SIZE = 50;

	private final CrewRepositoryPort crewRepositoryPort;
	private final ChallengeRepositoryPort challengeRepositoryPort;
	private final ChunkProcessor chunkProcessor;
	private final DeadLetterRepositoryPort deadLetterRepositoryPort;

	/** 기간 만료 크루 종료 처리 — 매일 00:05에 ACTIVE → COMPLETED 전환 + 남은 챌린지 ENDED */
	@Scheduled(cron = "0 5 0 * * *")
	public void completeExpiredCrews() {
		List<Crew> expiredCrews = crewRepositoryPort
				.findActiveCrewsEndedBefore(LocalDate.now());
		processCrews(expiredCrews);
	}

	/** 서버 시작 보정용 — 전체 미처리 건 조회 */
	public void compensateAllExpiredCrews() {
		List<Crew> expiredCrews = crewRepositoryPort
				.findActiveCrewsEndedBefore(LocalDate.now());
		processCrews(expiredCrews);
	}

	private void processCrews(List<Crew> crews) {
		if (crews.isEmpty()) {
			return;
		}

		List<String> crewIds = crews.stream().map(Crew::getId).toList();
		Map<String, Boolean> transitioned = new HashMap<>();
		ChunkProcessingResult<String> result = chunkProcessor.execute(crewIds, CHUNK_SIZE, id ->
				transitioned.put(id, completeCrew(id)));

		for (FailedItem<String> failed : result.failedItems()) {
			deadLetterRepositoryPort.save(DeadLetter.of(
					DeadLetterTaskType.CREW_COMPLETE,
					failed.item(),
					failed.errorMessage()
			));
		}

		long success = result.successItems().stream().filter(id -> Boolean.TRUE.equals(transitioned.get(id))).count();
		log.info("크루 종료 처리: 전체 {}건, 성공 {}건, 스킵 {}건, 실패 {}건",
				crews.size(), success, result.successCount() - success, result.failedCount());
	}

	private boolean completeCrew(String crewId) {
		// 회원탈퇴와 같이 챌린지 행을 먼저 잠근다.
		List<Challenge> remaining = challengeRepositoryPort
				.findAllByCrewIdAndStatusWithLock(crewId, ChallengeStatus.IN_PROGRESS);
		if (crewRepositoryPort.updateStatusIfUnchanged(crewId, CrewStatus.ACTIVE, CrewStatus.COMPLETED) == 0) {
			return false;
		}
		// 종료된 크루는 새 멤버를 받지 않는다. 단계 변경이 1행일 때만 같은 트랜잭션에서 닫는다.
		crewRepositoryPort.updateJoinStatus(crewId, CrewJoinStatus.CLOSED);
		for (Challenge challenge : remaining) {
			challenge.end();
			challengeRepositoryPort.save(challenge);
		}
		return true;
	}
}
