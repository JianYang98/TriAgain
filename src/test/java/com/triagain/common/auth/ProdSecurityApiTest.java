package com.triagain.common.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import com.triagain.user.domain.model.User;
import com.triagain.user.port.out.UserRepositoryPort;
import com.triagain.verification.domain.model.UploadSession;
import com.triagain.verification.port.out.UploadSessionRepositoryPort;

import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.response.Response;

/**
 * 운영 SecurityConfig 경계 — prod 프로필을 실제로 올려 지표·health 공개와 /internal/** 키 검사를 확인.
 * 업로드 세션 상태 조회의 JWT 인증·소유자 제한도 여기서 본다.
 * DB는 H2로 대체하고, prod yml이 환경변수로 요구하는 값만 테스트 값으로 채운다.
 * {@code @SpringBootTest}는 지표 export를 기본으로 끄므로(Prometheus 레지스트리 미생성) 다시 켠다.
 */
@SpringBootTest(
		webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = {
			"spring.datasource.url=jdbc:h2:mem:prodsecurity;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE",
			"spring.datasource.username=sa",
			"spring.datasource.password=",
			"spring.datasource.driver-class-name=org.h2.Driver",
			"spring.jpa.hibernate.ddl-auto=create-drop",
			"jwt.secret=dGVzdC1zZWNyZXQta2V5LWZvci1sb2NhbC1kZXZlbG9wbWVudC1vbmx5LXRyaWFnYWlu",
			"app.crypto.apple-refresh-key=dGVzdC1rZXktMzItYnl0ZXMtZm9yLWFlcy0yNTYtISE=",
			"internal.api-key=prod-security-test-key"
		})
@AutoConfigureObservability(tracing = false)
@ActiveProfiles({"test", "prod"})
class ProdSecurityApiTest {

	@LocalServerPort
	private int port;

	@LocalManagementPort
	private int managementPort;

	private final JwtProvider jwtProvider;
	private final JwtProvider expiredJwtProvider;
	private final UserRepositoryPort userRepository;
	private final UploadSessionRepositoryPort uploadSessionRepository;

	@Autowired
	ProdSecurityApiTest(
			JwtProvider jwtProvider,
			@Value("${jwt.secret}") String jwtSecret,
			UserRepositoryPort userRepository,
			UploadSessionRepositoryPort uploadSessionRepository
	) {
		this.jwtProvider = jwtProvider;
		this.expiredJwtProvider = new JwtProvider(jwtSecret, -60_000L, 0L);
		this.userRepository = userRepository;
		this.uploadSessionRepository = uploadSessionRepository;
	}

	@Test
	@DisplayName("운영에서 /actuator/prometheus는 인증 없이 200을 반환한다 — 외부 차단은 nginx·보안그룹이 맡는다")
	void prometheusIsPermittedWithoutAuthInProd() {
		// when
		Response response = RestAssured.given().port(managementPort).when().get("/actuator/prometheus");

		// then
		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.asString()).contains("application=\"triagain\"");
	}

	@Test
	@DisplayName("운영에서 /actuator/health는 인증 없이 200 UP이다 — 배포 헬스체크 유지")
	void healthStaysPublicInProd() {
		// when
		Response response = RestAssured.given().port(managementPort).when().get("/actuator/health");

		// then
		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.jsonPath().getString("status")).isEqualTo("UP");
	}

	@ParameterizedTest
	@ValueSource(strings = {"/actuator/env", "/actuator/configprops"})
	@DisplayName("운영에서 노출 목록 밖의 actuator 경로는 인증 없이 열리지 않는다")
	void otherActuatorEndpointsStayClosedInProd(String path) {
		// when
		Response response = RestAssured.given().port(managementPort).when().get(path);

		// then
		assertThat(response.statusCode()).isEqualTo(401);
	}

	@Test
	@DisplayName("서비스 포트에서는 /actuator/prometheus를 응답하지 않는다 — 지표는 관리 포트 전용")
	void prometheusIsNotServedOnServicePort() {
		// when
		Response response = RestAssured.given().port(port).when().get("/actuator/prometheus");

		// then
		assertThat(response.statusCode()).isNotEqualTo(200);
	}

	@Test
	@DisplayName("운영에서 API 키 없이 POST /internal/gc를 부르면 403이다")
	void gcTriggerRequiresInternalKeyInProd() {
		// when
		Response response = RestAssured.given().port(port).when().post("/internal/gc");

		// then
		assertThat(response.statusCode()).isEqualTo(403);
		assertThat(response.jsonPath().getString("error.code")).isEqualTo("FORBIDDEN");
	}

	@Test
	@DisplayName("운영에서 본인 JWT로 업로드 세션 상태를 조회하면 200 JSON을 반환한다")
	void owner_can_read_upload_session_status() {
		User owner = createPollingUser();
		Long sessionId = createPollingSession(owner);

		Response response = getUploadStatus(accessToken(jwtProvider, owner), sessionId);

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.contentType()).startsWith("application/json");
		assertThat(response.jsonPath().getLong("data.uploadSessionId")).isEqualTo(sessionId);
		assertThat(response.jsonPath().getString("data.status")).isEqualTo("PENDING");
	}

	@Test
	@DisplayName("운영에서 타인 세션과 존재하지 않는 세션은 동일한 404 JSON을 반환한다")
	void other_and_missing_upload_sessions_have_the_same_response() {
		Long sessionId = createPollingSession(createPollingUser());
		String token = accessToken(jwtProvider, createPollingUser());

		Response other = getUploadStatus(token, sessionId);
		Response missing = getUploadStatus(token, Long.MAX_VALUE);

		assertThat(other.statusCode()).isEqualTo(404);
		assertThat(missing.statusCode()).isEqualTo(404);
		assertThat(other.contentType()).startsWith("application/json").isEqualTo(missing.contentType());
		assertThat(other.jsonPath().getString("error.code")).isEqualTo("V004");
		assertThat(other.asString()).isEqualTo(missing.asString());
	}

	@Test
	@DisplayName("운영에서 만료된 JWT로 업로드 세션 상태를 조회하면 401을 반환한다")
	void expired_token_cannot_read_upload_session_status() {
		User owner = createPollingUser();
		Long sessionId = createPollingSession(owner);

		Response response = getUploadStatus(accessToken(expiredJwtProvider, owner), sessionId);

		assertThat(response.statusCode()).isEqualTo(401);
		assertThat(response.jsonPath().getString("error.code")).isEqualTo("A003");
	}

	@Test
	@DisplayName("운영에서 업로드 세션 ID를 Long으로 변환할 수 없으면 400을 반환한다")
	void malformed_upload_session_id_returns_400() {
		String token = accessToken(jwtProvider, createPollingUser());

		Response response = getUploadStatus(token, "invalid");

		assertThat(response.statusCode()).isEqualTo(400);
		assertThat(response.jsonPath().getString("error.code")).isEqualTo("C001");
	}

	private User createPollingUser() {
		String id = UUID.randomUUID().toString();
		return userRepository.save(User.createFromKakao(id, id.substring(0, 8), null, null));
	}

	private Long createPollingSession(User owner) {
		UploadSession session = UploadSession.create(
				owner.getId(), "polling-crew", owner.getId() + ".jpg", "image/jpeg");
		return uploadSessionRepository.save(session).getId();
	}

	private String accessToken(JwtProvider provider, User user) {
		return provider.createAccessToken(user.getId(), user.getProvider(), user.getTokenVersion());
	}

	private Response getUploadStatus(String token, Object sessionId) {
		return RestAssured.given().port(port).accept(ContentType.JSON)
				.auth().oauth2(token)
				.when().get("/upload-sessions/{id}", sessionId);
	}
}
