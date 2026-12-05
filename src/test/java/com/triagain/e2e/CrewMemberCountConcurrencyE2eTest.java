package com.triagain.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import com.triagain.common.util.IdGenerator;
import com.triagain.crew.application.scheduler.ActivateRecruitingCrewsScheduler;
import com.triagain.crew.application.scheduler.CompleteExpiredCrewsScheduler;
import com.triagain.crew.domain.model.Challenge;
import com.triagain.crew.domain.model.Crew;
import com.triagain.crew.domain.model.CrewMember;
import com.triagain.crew.domain.vo.ChallengeStatus;
import com.triagain.crew.domain.vo.CrewJoinStatus;
import com.triagain.crew.domain.vo.CrewStatus;
import com.triagain.crew.domain.vo.CrewVisibility;
import com.triagain.crew.domain.vo.VerificationType;
import com.triagain.crew.port.in.JoinCrewUseCase;
import com.triagain.crew.port.in.JoinCrewUseCase.JoinCrewCommand;
import com.triagain.crew.port.in.LeaveCrewUseCase;
import com.triagain.crew.port.out.CrewRepositoryPort;
import com.triagain.user.port.in.WithdrawUserUseCase;
import com.triagain.user.port.out.CrewMembershipPort;

import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;

@TestPropertySource(properties = "triagain.crew.lock-strategy=CONDITIONAL")
class CrewMemberCountConcurrencyE2eTest extends E2eTestBase {

	private static final String LEADER = "crew-count-leader";
	private static final String MEMBER = "crew-count-member";
	private static final String NEW_NAME = "수정한 크루";

	@MockitoSpyBean
	private CrewRepositoryPort repository;
	@MockitoSpyBean
	private CrewMembershipPort memberships;
	@Autowired
	private ActivateRecruitingCrewsScheduler activation;
	@Autowired
	private CompleteExpiredCrewsScheduler completion;
	@Autowired
	private JoinCrewUseCase join;
	@Autowired
	private LeaveCrewUseCase leave;
	@Autowired
	private WithdrawUserUseCase withdraw;
	@Autowired
	private TransactionTemplate transactions;
	@Autowired
	private JdbcTemplate jdbc;
	@Autowired
	private EntityManager entityManager;

	private ExecutorService workers;

	@BeforeEach
	void startWorkers() {
		workers = Executors.newFixedThreadPool(2);
	}

	@AfterEach
	void stopWorkers() throws InterruptedException {
		workers.shutdownNow();
		assertThat(workers.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
	}

	@Test
	void activationPreservesDepartureCommittedAfterCandidateRead() {
		// Given
		Crew crew = createCrew(CrewStatus.RECRUITING, LocalDate.now().plusDays(14), 10);
		doAnswer(invocation -> {
			Object candidates = invocation.callRealMethod();
			leave.leaveCrew(crew.getId(), MEMBER);
			return candidates;
		}).when(repository).findRecruitingCrewsStartedOnOrBefore(any(LocalDate.class));

		// When
		activation.activateRecruitingCrews();

		// Then
		assertCrew(crew, CrewStatus.ACTIVE, 9);
	}

	@Test
	void patchReadsJoinedMemberAfterWaitingForJoinCommit() throws Exception {
		// Given
		Crew crew = createCrew(CrewStatus.RECRUITING, LocalDate.now().plusDays(14), 1);
		createUser(MEMBER);
		CompletableFuture<Integer> joinHasWritten = new CompletableFuture<>();
		CountDownLatch commitJoin = new CountDownLatch(1);
		SaveGate patchSave = pausePatchBeforeSave();
		Future<?> joining = workers.submit(() -> transactions.executeWithoutResult(status -> {
			join.joinCrew(new JoinCrewCommand(MEMBER, crew.getId()));
			joinHasWritten.complete(backendPid());
			waitFor(commitJoin);
		}));

		// When
		ExtractableResponse<Response> response;
		try {
			int joinPid = get(joinHasWritten);
			Future<ExtractableResponse<Response>> patching = workers.submit(() -> patch(crew));
			// 수정본은 잠금 조회에서 대기한다. 회귀 코드의 평범한 조회는 저장 지점에 먼저 도달한다.
			await().atMost(Duration.ofSeconds(10)).until(() -> patchSave.reached().isDone() || blockedBy(joinPid));
			commitJoin.countDown();
			get(joining);
			patchSave.resume().countDown();
			response = get(patching);
		} finally {
			commitJoin.countDown();
			patchSave.resume().countDown();
		}

		// Then
		assertThat(response.statusCode()).isEqualTo(200);
		assertCrew(crew, CrewStatus.RECRUITING, 2);
		assertThat(response.jsonPath().getInt("data.currentMembers")).isEqualTo(2);
	}

	@Test
	void activationWaitsForPatchThatHasAlreadyReadCrew() throws Exception {
		// Given
		Crew crew = createCrew(CrewStatus.RECRUITING, LocalDate.now().plusDays(14), 1);
		SaveGate patchSave = pausePatchBeforeSave();
		Future<ExtractableResponse<Response>> patching = workers.submit(() -> patch(crew));

		// When
		Future<?> activating;
		try {
			int patchPid = get(patchSave.reached());
			activating = workers.submit(activation::activateRecruitingCrews);
			// 회귀 코드에서는 활성화가 먼저 커밋된 뒤 수정이 옛 상태를 저장한다.
			await().atMost(Duration.ofSeconds(10)).until(() -> activating.isDone() || blockedBy(patchPid));
		} finally {
			patchSave.resume().countDown();
		}
		ExtractableResponse<Response> response = get(patching);
		get(activating);

		// Then
		assertThat(response.statusCode()).isEqualTo(200);
		assertCrew(crew, CrewStatus.ACTIVE, 1);
		assertThat(repository.findById(crew.getId()).orElseThrow().getName()).isEqualTo(NEW_NAME);
	}

	@Test
	void completionWaitsForWithdrawalChallengeAndPreservesMemberCount() throws Exception {
		// Given
		Crew crew = createCrew(CrewStatus.ACTIVE, LocalDate.now().minusDays(1), 2);
		Challenge memberChallenge = createChallenge(MEMBER, crew.getId(), 1);
		Challenge leaderChallenge = createChallenge(LEADER, crew.getId(), 1);
		CompletableFuture<Integer> challengeWritten = new CompletableFuture<>();
		CountDownLatch removeMember = new CountDownLatch(1);
		doAnswer(invocation -> {
			entityManager.flush();
			challengeWritten.complete(backendPid());
			waitFor(removeMember);
			return invocation.callRealMethod();
		}).when(memberships).removeMember(eq(crew.getId()), eq(MEMBER));
		Future<?> withdrawing = workers.submit(() -> withdraw.withdraw(MEMBER));

		// When
		Future<?> completing;
		try {
			int withdrawPid = get(challengeWritten);
			completing = workers.submit(completion::completeExpiredCrews);
			await().atMost(Duration.ofSeconds(10)).until(() -> blockedBy(withdrawPid));
		} finally {
			removeMember.countDown();
		}
		get(withdrawing);
		get(completing);

		// Then
		assertCrew(crew, CrewStatus.COMPLETED, 1);
		assertChallengeEnded(memberChallenge);
		assertChallengeEnded(leaderChallenge);
	}

	private SaveGate pausePatchBeforeSave() {
		SaveGate gate = new SaveGate(new CompletableFuture<>(), new CountDownLatch(1));
		doAnswer(invocation -> {
			gate.reached().complete(backendPid());
			waitFor(gate.resume());
			return invocation.callRealMethod();
		}).when(repository).save(argThat(crew -> NEW_NAME.equals(crew.getName())));
		return gate;
	}

	private ExtractableResponse<Response> patch(Crew crew) {
		return givenAuthRequest(LEADER).body(Map.of("name", NEW_NAME))
				.patch("/crews/" + crew.getId()).then().extract();
	}

	private Crew createCrew(CrewStatus status, LocalDate endDate, int count) {
		createUser(LEADER);
		String id = IdGenerator.generate("CREW");
		Crew crew = Crew.of(id, LEADER, "경합 크루", "목표", "인증 내용", VerificationType.TEXT, 10, count,
				status, endDate.isBefore(LocalDate.now()) ? endDate.minusDays(7) : LocalDate.now(), endDate,
				true, Crew.generateInviteCode(), LocalDateTime.now(), Crew.DEFAULT_DEADLINE_TIME,
				null, CrewVisibility.PUBLIC, CrewJoinStatus.OPEN, 0L, List.of());
		repository.save(crew);
		repository.saveMember(CrewMember.createLeader(LEADER, id));
		for (int index = 1; index < count; index++) {
			String member = index == 1 ? MEMBER : MEMBER + index;
			createUser(member);
			repository.saveMember(CrewMember.createMember(member, id));
		}
		return crew;
	}

	private int backendPid() {
		return jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
	}

	private boolean blockedBy(int backendPid) {
		return Boolean.TRUE.equals(jdbc.queryForObject(
				"SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)))",
				Boolean.class, backendPid));
	}

	private void assertCrew(Crew crew, CrewStatus status, int expectedMembers) {
		assertThat(jdbc.queryForObject("SELECT status FROM crews WHERE id = ?", String.class, crew.getId()))
				.isEqualTo(status.name());
		long members = jdbc.queryForObject(
				"SELECT count(*) FROM crew_members WHERE crew_id = ?", Long.class, crew.getId());
		assertThat(members).isEqualTo(expectedMembers);
		assertThat(jdbc.queryForObject("SELECT current_members FROM crews WHERE id = ?", Integer.class, crew.getId()))
				.isEqualTo((int) members);
	}

	private void assertChallengeEnded(Challenge challenge) {
		assertThat(challengeRepositoryPort.findById(challenge.getId()).orElseThrow().getStatus())
				.isEqualTo(ChallengeStatus.ENDED);
	}

	private static void waitFor(CountDownLatch latch) {
		try {
			assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			fail("경합 테스트 동기화 중 인터럽트", interrupted);
		}
	}

	private static <T> T get(Future<T> future) throws Exception {
		return future.get(15, TimeUnit.SECONDS);
	}

	private record SaveGate(CompletableFuture<Integer> reached, CountDownLatch resume) {
	}
}
