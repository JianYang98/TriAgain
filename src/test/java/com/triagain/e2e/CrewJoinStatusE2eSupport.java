package com.triagain.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.triagain.common.exception.BusinessException;
import com.triagain.common.exception.ErrorCode;
import com.triagain.common.util.IdGenerator;
import com.triagain.crew.application.CrewLockProperties;
import com.triagain.crew.application.CrewLockProperties.LockStrategy;
import com.triagain.crew.domain.model.Crew;
import com.triagain.crew.domain.model.CrewMember;
import com.triagain.crew.domain.vo.CrewJoinStatus;
import com.triagain.crew.domain.vo.CrewStatus;
import com.triagain.crew.domain.vo.CrewVisibility;
import com.triagain.crew.domain.vo.VerificationType;
import com.triagain.crew.port.in.ChangeJoinStatusUseCase;
import com.triagain.crew.port.in.ChangeJoinStatusUseCase.ChangeJoinStatusCommand;
import com.triagain.crew.port.in.JoinCrewByInviteCodeUseCase;
import com.triagain.crew.port.in.JoinCrewByInviteCodeUseCase.JoinByInviteCodeCommand;
import com.triagain.crew.port.in.JoinCrewUseCase;
import com.triagain.crew.port.in.JoinCrewUseCase.JoinCrewCommand;
import com.triagain.crew.port.in.LeaveCrewUseCase;
import com.triagain.user.port.in.WithdrawUserUseCase;

import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;

/**
 * 가입 상태(열기·닫기) 실DB E2E 공통 — 크루 준비, 실DB 검증, 락 대기 관측.
 * 서브클래스가 전략을 속성으로 고르고 {@link #expectedStrategy()}로 같은 값을 적는다.
 */
abstract class CrewJoinStatusE2eSupport extends E2eTestBase {

	protected static final String LEADER = "join-status-leader";
	protected static final String NEW_NAME = "수정한 크루";

	@Autowired
	protected JoinCrewUseCase joinUseCase;
	@Autowired
	protected JoinCrewByInviteCodeUseCase joinByInviteUseCase;
	@Autowired
	protected ChangeJoinStatusUseCase changeJoinStatusUseCase;
	@Autowired
	protected LeaveCrewUseCase leave;
	@Autowired
	protected WithdrawUserUseCase withdraw;
	@Autowired
	protected TransactionTemplate transactions;
	@Autowired
	protected JdbcTemplate jdbc;
	@Autowired
	private CrewLockProperties lockProperties;

	protected ExecutorService workers;

	/** 클래스가 쓰기로 한 가입 전략 — 속성이 빠져 기본(PESSIMISTIC)으로 도는 것을 막는다 */
	protected abstract LockStrategy expectedStrategy();

	@BeforeEach
	void startWorkers() {
		assertThat(lockProperties.getLockStrategy()).isEqualTo(expectedStrategy());
		workers = Executors.newFixedThreadPool(5);
	}

	@AfterEach
	void stopWorkers() throws InterruptedException {
		workers.shutdownNow();
		assertThat(workers.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
	}

	/** 가입 경로 — 공개 크루는 크루 ID로, 비공개 크루는 초대코드로 가입한다 */
	protected enum Route {
		PUBLIC(CrewVisibility.PUBLIC), INVITE(CrewVisibility.PRIVATE);

		private final CrewVisibility visibility;

		Route(CrewVisibility visibility) {
			this.visibility = visibility;
		}
	}

	/** 호출에 끼워 넣은 정지 장치 — 첫 호출만 진입을 알리고 resume까지 멈춘 뒤, 모든 호출이 실제 메서드를 실행한다 */
	protected static final class Gate {

		private final CompletableFuture<Void> reached = new CompletableFuture<>();
		private final CountDownLatch resume = new CountDownLatch(1);
		private final AtomicBoolean first = new AtomicBoolean(true);

		Object hold(InvocationOnMock invocation) throws Throwable {
			if (first.compareAndSet(true, false)) {
				reached.complete(null);
				waitFor(resume);
			}
			return invocation.callRealMethod();
		}

		CompletableFuture<Void> reached() {
			return reached;
		}

		void resume() {
			resume.countDown();
		}
	}

	// ===== 데이터 준비 =====

	protected String member(int index) {
		return "join-status-member-" + index;
	}

	protected String newUser(String name) {
		String userId = "join-status-" + name;
		createUser(userId);
		return userId;
	}

	/** 크루장 + 멤버(member(1)~)로 memberCount명을 채운 크루 — 저장은 처음 INSERT라 가입 상태는 OPEN */
	protected Crew createCrew(Route route, CrewStatus status, boolean allowLateJoin, int maxMembers,
			int memberCount) {
		createUser(LEADER);
		String id = IdGenerator.generate("CREW");
		LocalDate startDate = LocalDate.now().plusDays(status == CrewStatus.RECRUITING ? 1 : -1);
		Crew crew = Crew.of(id, LEADER, "가입 상태 크루", "목표", "인증 내용", VerificationType.TEXT, maxMembers,
				memberCount, status, startDate, LocalDate.now().plusDays(30), allowLateJoin,
				Crew.generateInviteCode(), LocalDateTime.now(), Crew.DEFAULT_DEADLINE_TIME, null,
				route.visibility, CrewJoinStatus.OPEN, 0L, List.of());
		crewRepositoryPort.save(crew);
		crewRepositoryPort.saveMember(CrewMember.createLeader(LEADER, id));
		for (int index = 1; index < memberCount; index++) {
			createUser(member(index));
			crewRepositoryPort.saveMember(CrewMember.createMember(member(index), id));
		}
		return crew;
	}

	// ===== 실제 유스케이스 호출 =====

	protected void join(Route route, Crew crew, String userId) {
		switch (route) {
			case PUBLIC -> joinUseCase.joinCrew(new JoinCrewCommand(userId, crew.getId()));
			case INVITE -> joinByInviteUseCase.joinByInviteCode(
					new JoinByInviteCodeCommand(userId, crew.getInviteCode()));
		}
	}

	protected void changeJoinStatus(String actor, Crew crew, CrewJoinStatus joinStatus) {
		changeJoinStatusUseCase.changeJoinStatus(new ChangeJoinStatusCommand(actor, crew.getId(), joinStatus));
	}

	/** 자리 하나가 남은 크루(정원 3, 2명)의 마지막 자리에 가입한다 — 인원이 정원이 되고 CLOSED여야 한다 */
	protected void joinLastSeat(Route route) {
		Crew crew = createCrew(route, CrewStatus.RECRUITING, false, 3, 2);

		join(route, crew, newUser("joiner"));

		assertCrew(crew, 3, CrewJoinStatus.CLOSED);
	}

	// ===== HTTP =====

	protected ExtractableResponse<Response> httpJoin(Route route, Crew crew, String userId) {
		return switch (route) {
			case PUBLIC -> authPost(userId, "/crews/" + crew.getId() + "/join", Map.of());
			case INVITE -> authPost(userId, "/crews/join", Map.of("inviteCode", crew.getInviteCode()));
		};
	}

	protected ExtractableResponse<Response> httpChangeJoinStatus(String actor, Crew crew, String joinStatus) {
		return patchBody(actor, crew, Map.of("joinStatus", joinStatus));
	}

	/** body가 null이면 본문 없이 보낸다. String은 그대로(깨진 JSON 포함) 보낸다 */
	protected ExtractableResponse<Response> patchBody(String actor, Crew crew, Object body) {
		var request = givenAuthRequest(actor);
		if (body != null) {
			request = request.body(body);
		}
		return request.when().patch("/crews/" + crew.getId() + "/join-status").then().extract();
	}

	/** 크루 상세 조회 — 멤버만 볼 수 있다 */
	protected ExtractableResponse<Response> httpGetDetail(String userId, Crew crew) {
		return givenAuthRequest(userId).when().get("/crews/" + crew.getId()).then().extract();
	}

	protected ExtractableResponse<Response> httpLeave(String userId, Crew crew) {
		return givenAuthRequest(userId).when().delete("/crews/" + crew.getId() + "/members/me")
				.then().extract();
	}

	protected static void assertError(ExtractableResponse<Response> response, int status, String code) {
		assertThat(response.statusCode()).isEqualTo(status);
		assertThat(response.jsonPath().getString("error.code")).isEqualTo(code);
	}

	// ===== 실DB 검증 =====

	/** 끝난 뒤 별도 쿼리로 current_members = COUNT(crew_members)와 가입 상태를 확인한다 */
	protected void assertCrew(Crew crew, int expectedMembers, CrewJoinStatus expectedJoinStatus) {
		long members = jdbc.queryForObject(
				"SELECT count(*) FROM crew_members WHERE crew_id = ?", Long.class, crew.getId());
		assertThat(members).isEqualTo(expectedMembers);
		assertThat(jdbc.queryForObject("SELECT current_members FROM crews WHERE id = ?", Integer.class, crew.getId()))
				.isEqualTo((int) members);
		assertThat(jdbc.queryForObject("SELECT join_status FROM crews WHERE id = ?", String.class, crew.getId()))
				.isEqualTo(expectedJoinStatus.name());
	}

	protected String statusOf(Crew crew) {
		return jdbc.queryForObject("SELECT status FROM crews WHERE id = ?", String.class, crew.getId());
	}

	// ===== 락 대기 관측 =====

	protected int backendPid() {
		return jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
	}

	protected boolean blockedBy(int backendPid) {
		return Boolean.TRUE.equals(jdbc.queryForObject(
				"SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)))",
				Boolean.class, backendPid));
	}

	/** 다른 세션(backendPid)의 락 때문에 blocked가 대기 중인 것을 관측한다. 대기 없이 끝났다면 관측 실패다 */
	protected void awaitBlockedBy(int backendPid, Future<?> blocked) {
		await().atMost(Duration.ofSeconds(10)).until(() -> blockedBy(backendPid) || blocked.isDone());
		assertThat(blocked.isDone()).as("락 대기를 관측하기 전에 끝났다").isFalse();
	}

	// ===== 동기화·거절 확인 =====

	protected static void waitFor(CountDownLatch latch) {
		try {
			assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			fail("경합 테스트 동기화 중 인터럽트", interrupted);
		}
	}

	protected static <T> T get(Future<T> future) throws Exception {
		return future.get(15, TimeUnit.SECONDS);
	}

	/** 다른 스레드에서 실행한 작업이 BusinessException으로 거절된 코드를 돌려준다. 성공했으면 실패 */
	protected static ErrorCode rejectedWith(Future<?> future) throws Exception {
		try {
			future.get(15, TimeUnit.SECONDS);
		} catch (ExecutionException failed) {
			assertThat(failed.getCause()).isInstanceOf(BusinessException.class);
			return ((BusinessException) failed.getCause()).getErrorCode();
		}
		return fail("거절되어야 하는데 성공했다");
	}

	protected static void assertRejected(ThrowingCallable action, ErrorCode expected) {
		assertThatThrownBy(action).isInstanceOfSatisfying(BusinessException.class,
				rejected -> assertThat(rejected.getErrorCode()).isEqualTo(expected));
	}
}
