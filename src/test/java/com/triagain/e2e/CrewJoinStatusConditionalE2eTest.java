package com.triagain.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.triagain.common.exception.ErrorCode;
import com.triagain.crew.application.CrewLockProperties.LockStrategy;
import com.triagain.crew.domain.model.Crew;
import com.triagain.crew.domain.vo.CrewJoinStatus;
import com.triagain.crew.domain.vo.CrewStatus;
import com.triagain.crew.port.out.CrewRepositoryPort;

import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;

/**
 * 기본 전략 CONDITIONAL의 가입 상태 실DB E2E — 닫힌 크루 가입 거절·마지막 자리 자동 닫기·열기·닫기 경합.
 * 락 대기 행(#8a·#8b)은 상대 세션이 실제로 막혀 있음을 관측한 뒤에만 커밋한다.
 */
@TestPropertySource(properties = "triagain.crew.lock-strategy=CONDITIONAL")
class CrewJoinStatusConditionalE2eTest extends CrewJoinStatusE2eSupport {

	@MockitoSpyBean
	private CrewRepositoryPort repository;

	@Override
	protected LockStrategy expectedStrategy() {
		return LockStrategy.CONDITIONAL;
	}

	// ===== #1 닫힌 뒤 가입 =====

	@Test
	@DisplayName("#1-공개 첫 조회가 OPEN을 읽은 뒤 크루장이 닫고 커밋하면 가입 UPDATE가 0행이 되어 CR027로 거절되고 인원은 그대로다")
	void r1_public_closedAfterFirstRead() throws Exception {
		closedAfterFirstRead(Route.PUBLIC);
	}

	@Test
	@DisplayName("#1-초대 첫 조회가 OPEN을 읽은 뒤 크루장이 닫고 커밋하면 가입 UPDATE가 0행이 되어 CR027로 거절되고 인원은 그대로다")
	void r1_invite_closedAfterFirstRead() throws Exception {
		closedAfterFirstRead(Route.INVITE);
	}

	private void closedAfterFirstRead(Route route) throws Exception {
		// Given: 자리가 남은 OPEN 크루. 가입은 첫 조회(OPEN)를 마치고 incrementMembersIfOpen 진입에서 멈춘다
		Crew crew = createCrew(route, CrewStatus.RECRUITING, false, 4, 2);
		String joiner = newUser("joiner");
		Gate gate = new Gate();
		doAnswer(gate::hold).when(repository).incrementMembersIfOpen(crew.getId());
		Future<?> joining = workers.submit(() -> join(route, crew, joiner));

		// When: 멈춘 사이 크루장이 실제 유스케이스로 닫고 커밋한 뒤 가입을 재개한다
		try {
			get(gate.reached());
			changeJoinStatus(LEADER, crew, CrewJoinStatus.CLOSED);
		} finally {
			gate.resume();
		}

		// Then: 0행 뒤 다시 읽은 크루가 닫혀 있어 CR027
		assertThat(rejectedWith(joining)).isEqualTo(ErrorCode.CREW_JOIN_CLOSED);
		assertCrew(crew, 2, CrewJoinStatus.CLOSED);
	}

	// ===== #2 마지막 자리 가입 =====

	@Test
	@DisplayName("#2-공개 마지막 자리에 가입하면 인원이 정원이 되고 CLOSED가 된다")
	void r2_public_lastSeatCloses() {
		joinLastSeat(Route.PUBLIC);
	}

	@Test
	@DisplayName("#2-초대 마지막 자리에 가입하면 인원이 정원이 되고 CLOSED가 된다")
	void r2_invite_lastSeatCloses() {
		joinLastSeat(Route.INVITE);
	}

	// ===== #3 마지막 자리 동시 가입 =====

	@Test
	@DisplayName("#3 마지막 한 자리에 5건이 동시에 가입하면 1건만 성공하고 나머지는 모두 CR002이며 CLOSED, 인원은 정원이다")
	void r3_lastSeatRace() throws Exception {
		// Given
		Crew crew = createCrew(Route.PUBLIC, CrewStatus.RECRUITING, false, 3, 2);
		int contenders = 5;
		CountDownLatch start = new CountDownLatch(1);
		List<Future<ExtractableResponse<Response>>> attempts = new ArrayList<>();
		for (int index = 0; index < contenders; index++) {
			String user = newUser("racer-" + index);
			attempts.add(workers.submit(() -> {
				waitFor(start);
				return httpJoin(Route.PUBLIC, crew, user);
			}));
		}

		// When
		start.countDown();
		List<ExtractableResponse<Response>> responses = new ArrayList<>();
		for (Future<ExtractableResponse<Response>> attempt : attempts) {
			responses.add(get(attempt));
		}

		// Then
		assertThat(responses).filteredOn(response -> response.statusCode() == 201).hasSize(1);
		assertThat(responses.stream().filter(response -> response.statusCode() != 201)
				.map(response -> response.jsonPath().getString("error.code")).toList())
				.hasSize(contenders - 1).allMatch("CR002"::equals);
		assertCrew(crew, 3, CrewJoinStatus.CLOSED);
	}

	// ===== #4·#5 꽉 찬 뒤 나감 =====

	@Test
	@DisplayName("#4-나가기 가입으로 꽉 찬 CLOSED 크루에서 한 명이 나간 뒤 다른 사람이 가입하면 CR027이고 CLOSED가 유지된다")
	void r4_leave_staysClosed() {
		Crew crew = fillByJoin();

		leave.leaveCrew(crew.getId(), member(1));

		assertCrew(crew, 2, CrewJoinStatus.CLOSED);
		assertRejected(() -> join(Route.PUBLIC, crew, newUser("late")), ErrorCode.CREW_JOIN_CLOSED);
		assertCrew(crew, 2, CrewJoinStatus.CLOSED);
	}

	@Test
	@DisplayName("#4-탈퇴 가입으로 꽉 찬 CLOSED 크루에서 한 명이 회원 탈퇴한 뒤 다른 사람이 가입하면 CR027이고 CLOSED가 유지된다")
	void r4_withdraw_staysClosed() {
		Crew crew = fillByJoin();

		withdraw.withdraw(member(1));

		assertCrew(crew, 2, CrewJoinStatus.CLOSED);
		assertRejected(() -> join(Route.PUBLIC, crew, newUser("late")), ErrorCode.CREW_JOIN_CLOSED);
		assertCrew(crew, 2, CrewJoinStatus.CLOSED);
	}

	@Test
	@DisplayName("#5 나간 뒤 크루장이 열면 가입에 성공하고 다시 꽉 차면 CLOSED가 된다")
	void r5_reopenThenFillAgain() {
		// Given: 가입으로 꽉 참(CLOSED) → 한 명 나감(CLOSED 유지)
		Crew crew = fillByJoin();
		leave.leaveCrew(crew.getId(), member(1));

		// When: 크루장이 열고 새로 가입
		changeJoinStatus(LEADER, crew, CrewJoinStatus.OPEN);
		assertCrew(crew, 2, CrewJoinStatus.OPEN);
		join(Route.PUBLIC, crew, newUser("late"));

		// Then
		assertCrew(crew, 3, CrewJoinStatus.CLOSED);
	}

	/** 정원 3 크루(크루장 + member(1))의 마지막 자리를 실제 가입으로 채워, CLOSED가 가입 경로로 만들어지게 한다 */
	private Crew fillByJoin() {
		Crew crew = createCrew(Route.PUBLIC, CrewStatus.RECRUITING, false, 3, 2);
		join(Route.PUBLIC, crew, newUser("last"));
		assertCrew(crew, 3, CrewJoinStatus.CLOSED);
		return crew;
	}

	// ===== #6 예전 객체로 save() =====

	@Test
	@DisplayName("#6 OPEN으로 읽어 둔 예전 객체로 크루를 저장해도 이름만 저장되고 CLOSED와 인원은 그대로다")
	void r6_staleSaveKeepsClosed() {
		// Given: 닫기 전에 읽어 둔 예전 객체(OPEN)
		Crew crew = createCrew(Route.PUBLIC, CrewStatus.RECRUITING, false, 4, 2);
		Crew stale = repository.findById(crew.getId()).orElseThrow();
		assertThat(stale.getJoinStatus()).isEqualTo(CrewJoinStatus.OPEN);
		changeJoinStatus(LEADER, crew, CrewJoinStatus.CLOSED);
		stale.update(NEW_NAME, null, null, null, null);

		// When: 예전 객체로 실제 CrewJpaAdapter.save() 호출
		repository.save(stale);

		// Then
		assertThat(jdbc.queryForObject("SELECT name FROM crews WHERE id = ?", String.class, crew.getId()))
				.isEqualTo(NEW_NAME);
		assertCrew(crew, 2, CrewJoinStatus.CLOSED);
	}

	// ===== #7 크루장 회원 탈퇴 =====

	@Test
	@DisplayName("#7 크루장이 회원 탈퇴해 크루장이 바뀌어도 가입 상태는 유지되고 새 크루장이 열 수 있다")
	void r7_leaderWithdrawal_keepsJoinStatus() {
		// Given: 닫힌 크루
		Crew crew = createCrew(Route.PUBLIC, CrewStatus.RECRUITING, false, 5, 2);
		changeJoinStatus(LEADER, crew, CrewJoinStatus.CLOSED);

		// When: 크루장이 회원 탈퇴 → member(1)에게 위임
		withdraw.withdraw(LEADER);

		// Then
		assertThat(jdbc.queryForObject("SELECT creator_id FROM crews WHERE id = ?", String.class, crew.getId()))
				.isEqualTo(member(1));
		assertCrew(crew, 1, CrewJoinStatus.CLOSED);
		changeJoinStatus(member(1), crew, CrewJoinStatus.OPEN);
		assertCrew(crew, 1, CrewJoinStatus.OPEN);
	}

	// ===== #8a 닫기 미커밋 중 가입 =====

	@Test
	@DisplayName("#8a-공개 닫기가 커밋 전이면 가입은 incrementMembersIfOpen에서 락 대기하고, 닫기 커밋 뒤 CR027이며 인원·멤버십은 그대로다")
	void r8a_public_joinWaitsForUncommittedClose() throws Exception {
		joinWaitsForUncommittedClose(Route.PUBLIC);
	}

	@Test
	@DisplayName("#8a-초대 닫기가 커밋 전이면 가입은 incrementMembersIfOpen에서 락 대기하고, 닫기 커밋 뒤 CR027이며 인원·멤버십은 그대로다")
	void r8a_invite_joinWaitsForUncommittedClose() throws Exception {
		joinWaitsForUncommittedClose(Route.INVITE);
	}

	private void joinWaitsForUncommittedClose(Route route) throws Exception {
		// Given: 닫기를 바깥 트랜잭션에서 실행하고 커밋을 미룬다
		Crew crew = createCrew(route, CrewStatus.RECRUITING, false, 4, 2);
		String joiner = newUser("joiner");
		CompletableFuture<Integer> closeWritten = new CompletableFuture<>();
		CountDownLatch commitClose = new CountDownLatch(1);
		Future<?> closing = workers.submit(() -> transactions.executeWithoutResult(status -> {
			changeJoinStatus(LEADER, crew, CrewJoinStatus.CLOSED);
			closeWritten.complete(backendPid());
			waitFor(commitClose);
		}));

		// When: 가입이 첫 조회(OPEN)를 지나 닫기 세션의 행 잠금에 막힌 것을 관측한 뒤에야 닫기를 커밋한다
		Future<?> joining;
		try {
			int closePid = get(closeWritten);
			joining = workers.submit(() -> join(route, crew, joiner));
			awaitBlockedBy(closePid, joining);
		} finally {
			commitClose.countDown();
		}
		get(closing);

		// Then
		assertThat(rejectedWith(joining)).isEqualTo(ErrorCode.CREW_JOIN_CLOSED);
		assertCrew(crew, 2, CrewJoinStatus.CLOSED);
	}

	// ===== #8b 마지막 자리 가입 미커밋 중 닫기 =====

	@Test
	@DisplayName("#8b 마지막 자리 가입이 커밋 전이면 닫기의 잠금 조회가 대기하고, 가입 커밋 뒤 닫기는 CR002이며 인원은 정원, CLOSED다")
	void r8b_closeWaitsForUncommittedLastSeat() throws Exception {
		// Given: 마지막 자리 가입(incrementMembersIfOpen 완료)을 바깥 트랜잭션에서 실행하고 커밋을 미룬다
		Crew crew = createCrew(Route.PUBLIC, CrewStatus.RECRUITING, false, 3, 2);
		String joiner = newUser("joiner");
		CompletableFuture<Integer> joinWritten = new CompletableFuture<>();
		CountDownLatch commitJoin = new CountDownLatch(1);
		Future<?> joining = workers.submit(() -> transactions.executeWithoutResult(status -> {
			join(Route.PUBLIC, crew, joiner);
			joinWritten.complete(backendPid());
			waitFor(commitJoin);
		}));

		// When: 닫기가 가입 세션의 행 잠금에 막힌 것을 관측한 뒤에야 가입을 커밋한다
		Future<?> closing;
		try {
			int joinPid = get(joinWritten);
			closing = workers.submit(() -> changeJoinStatus(LEADER, crew, CrewJoinStatus.CLOSED));
			awaitBlockedBy(joinPid, closing);
		} finally {
			commitJoin.countDown();
		}
		get(joining);

		// Then: 기다린 뒤 만석을 읽어 CR002
		assertThat(rejectedWith(closing)).isEqualTo(ErrorCode.CREW_FULL);
		assertCrew(crew, 3, CrewJoinStatus.CLOSED);
	}

	// ===== #11 HTTP: 닫기·열기 =====

	@Test
	@DisplayName("#11-공개 HTTP로 닫으면 가입은 409 CR027이고, 다시 열면 가입에 성공한다")
	void r11_public_closeThenOpen() {
		closeThenOpenOverHttp(Route.PUBLIC);
	}

	@Test
	@DisplayName("#11-초대 HTTP로 닫으면 초대코드 가입은 409 CR027이고, 다시 열면 가입에 성공한다")
	void r11_invite_closeThenOpen() {
		closeThenOpenOverHttp(Route.INVITE);
	}

	private void closeThenOpenOverHttp(Route route) {
		Crew crew = createCrew(route, CrewStatus.RECRUITING, false, 4, 2);

		ExtractableResponse<Response> closed = httpChangeJoinStatus(LEADER, crew, "CLOSED");
		assertThat(closed.statusCode()).isEqualTo(200);
		assertThat(closed.jsonPath().getString("data.joinStatus")).isEqualTo("CLOSED");
		assertThat(httpGetDetail(LEADER, crew).jsonPath().getString("data.joinStatus")).isEqualTo("CLOSED");
		assertError(httpJoin(route, crew, newUser("blocked")), 409, "CR027");
		assertCrew(crew, 2, CrewJoinStatus.CLOSED);

		ExtractableResponse<Response> reopened = httpChangeJoinStatus(LEADER, crew, "OPEN");
		assertThat(reopened.statusCode()).isEqualTo(200);
		assertThat(reopened.jsonPath().getString("data.joinStatus")).isEqualTo("OPEN");
		assertThat(httpGetDetail(LEADER, crew).jsonPath().getString("data.joinStatus")).isEqualTo("OPEN");
		assertThat(httpJoin(route, crew, newUser("welcome")).statusCode()).isEqualTo(201);
		assertCrew(crew, 3, CrewJoinStatus.OPEN);
	}

	@Test
	@DisplayName("#11-꽉참 HTTP로 꽉 채운 뒤 한 명이 나가면 가입은 409 CR027이고, 크루장이 열면 가입에 성공한다")
	void r11_full_leaveThenOpen() {
		// Given: HTTP 가입으로 꽉 참(CLOSED) → HTTP로 한 명 나감
		Crew crew = createCrew(Route.PUBLIC, CrewStatus.RECRUITING, false, 3, 2);
		assertThat(httpJoin(Route.PUBLIC, crew, newUser("last")).statusCode()).isEqualTo(201);
		assertCrew(crew, 3, CrewJoinStatus.CLOSED);
		assertThat(httpLeave(member(1), crew).statusCode()).isEqualTo(204);

		// When · Then
		assertError(httpJoin(Route.PUBLIC, crew, newUser("late")), 409, "CR027");
		assertThat(httpChangeJoinStatus(LEADER, crew, "OPEN").statusCode()).isEqualTo(200);
		assertThat(httpJoin(Route.PUBLIC, crew, newUser("late")).statusCode()).isEqualTo(201);
		assertCrew(crew, 3, CrewJoinStatus.CLOSED);
	}

	// ===== #12 단계 경합 =====

	@Test
	@DisplayName("#12-공개 단계 검사를 통과한 뒤 크루가 ACTIVE(중간 가입 불허)로 바뀌면 가입 UPDATE가 0행이 되어 CR003이고 인원은 그대로다")
	void r12_public_stageChangedAfterCheck() throws Exception {
		stageChangedAfterCheck(Route.PUBLIC);
	}

	@Test
	@DisplayName("#12-초대 단계 검사를 통과한 뒤 크루가 ACTIVE(중간 가입 불허)로 바뀌면 가입 UPDATE가 0행이 되어 CR003이고 인원은 그대로다")
	void r12_invite_stageChangedAfterCheck() throws Exception {
		stageChangedAfterCheck(Route.INVITE);
	}

	@Test
	@DisplayName("#12-대조군-공개 같은 흐름에서 크루가 ACTIVE + 중간 가입 허용이면 가입에 성공한다")
	void r12_control_public_lateJoinAllowed() throws Exception {
		stageChangedButLateJoinAllowed(Route.PUBLIC);
	}

	@Test
	@DisplayName("#12-대조군-초대 같은 흐름에서 크루가 ACTIVE + 중간 가입 허용이면 가입에 성공한다")
	void r12_control_invite_lateJoinAllowed() throws Exception {
		stageChangedButLateJoinAllowed(Route.INVITE);
	}

	private void stageChangedAfterCheck(Route route) throws Exception {
		Crew crew = createCrew(route, CrewStatus.RECRUITING, false, 4, 2);

		Future<?> joining = joinAcrossActivation(route, crew);

		assertThat(rejectedWith(joining)).isEqualTo(ErrorCode.CREW_NOT_RECRUITING);
		assertThat(statusOf(crew)).isEqualTo("ACTIVE");
		assertCrew(crew, 2, CrewJoinStatus.OPEN);
	}

	private void stageChangedButLateJoinAllowed(Route route) throws Exception {
		Crew crew = createCrew(route, CrewStatus.RECRUITING, true, 4, 2);

		Future<?> joining = joinAcrossActivation(route, crew);

		get(joining);
		assertThat(statusOf(crew)).isEqualTo("ACTIVE");
		assertCrew(crew, 3, CrewJoinStatus.OPEN);
	}

	/** 가입이 첫 조회·단계 검사를 마치고 incrementMembersIfOpen 진입에서 멈춘 사이, 크루가 RECRUITING에서 ACTIVE로 커밋된다 */
	private Future<?> joinAcrossActivation(Route route, Crew crew) throws Exception {
		Gate gate = new Gate();
		String joiner = newUser("joiner");
		doAnswer(gate::hold).when(repository).incrementMembersIfOpen(crew.getId());
		Future<?> joining = workers.submit(() -> join(route, crew, joiner));
		try {
			get(gate.reached());
			int moved = transactions.execute(status -> repository.updateStatusIfUnchanged(
					crew.getId(), CrewStatus.RECRUITING, CrewStatus.ACTIVE));
			assertThat(moved).isEqualTo(1);
		} finally {
			gate.resume();
		}
		return joining;
	}

	// ===== #13 요청 본문 오류 =====

	@ParameterizedTest(name = "#13 {0}")
	@MethodSource("malformedBodies")
	void r13_malformedBody_returnsInvalidInput(String label, String body) {
		// Given: 크루장이 보내는 PATCH
		Crew crew = createCrew(Route.PUBLIC, CrewStatus.RECRUITING, false, 4, 2);

		// When
		ExtractableResponse<Response> response = patchBody(LEADER, crew, body);

		// Then: 모두 400 C001이고 가입 상태는 그대로다
		assertError(response, 400, "C001");
		assertCrew(crew, 2, CrewJoinStatus.OPEN);
	}

	static Stream<Arguments> malformedBodies() {
		return Stream.of(
				Arguments.of("enum 오타 \"CLOSE\"", "{\"joinStatus\":\"CLOSE\"}"),
				Arguments.of("범위 밖 숫자 2", "{\"joinStatus\":2}"),
				Arguments.of("깨진 JSON", "{\"joinStatus\":"),
				Arguments.of("빈 본문", null),
				Arguments.of("joinStatus 누락", "{}"),
				Arguments.of("joinStatus null", "{\"joinStatus\":null}"));
	}
}
