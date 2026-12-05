package com.triagain.crew.infra;

import static org.assertj.core.api.Assertions.assertThat;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * V27 되채우기 검증 — 전용 TestContainers + Flyway API로 V26까지 적용한 뒤 크루를 넣고 V27을 적용한다.
 *
 * 스프링 컨텍스트가 뜨면 최신 마이그레이션이 이미 적용돼 있어, 그 뒤에 넣은 행으로는 되채우기를 확인할 수 없다.
 * 그래서 컨텍스트 없이 Flyway를 직접 두 번 돌린다. 만석 한 행만 넣으면 V27의 {@code >=}가 {@code =}로
 * 좁아져도 통과하므로 정원 초과 행과 미달 행을 함께 넣는다(crews에는 인원 CHECK 제약이 없다).
 * 종료된 미달 행은 {@code OR status = 'COMPLETED'}를, 모집중·진행중 미달 행은 단계와 무관하게 닫도록
 * 잘못 넓힌 경우를 잡는다.
 */
@Tag("integration")
@Testcontainers
class CrewJoinStatusMigrationIntegrationTest {

	@Container
	static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
			.withDatabaseName("triagain_v27")
			.withUsername("v27user")
			.withPassword("v27pass");

	private static JdbcTemplate jdbc;

	@BeforeAll
	static void migrateAcrossV27() {
		flyway().target("26").load().migrate();
		jdbc = new JdbcTemplate(new DriverManagerDataSource(
				POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
		assertThat(joinStatusColumnCount()).as("V27 적용 전에는 join_status 컬럼이 없다").isZero();

		insertCrew("CREW-FULL", "FULL01", "RECRUITING", 5, 5);
		insertCrew("CREW-OVER", "OVER01", "RECRUITING", 5, 6);
		insertCrew("CREW-ROOM", "ROOM01", "RECRUITING", 5, 3);
		insertCrew("CREW-LIVE", "LIVE01", "ACTIVE", 5, 3);
		insertCrew("CREW-DONE", "DONE01", "COMPLETED", 5, 3);

		flyway().load().migrate();
		assertThat(joinStatusColumnCount()).as("V27 적용 뒤에는 join_status 컬럼이 있다").isEqualTo(1);
	}

	@Test
	@DisplayName("V27: 정원이 정확히 찬 크루는 CLOSED로 되채운다")
	void fullCrew_backfilledClosed() {
		assertThat(joinStatusOf("CREW-FULL")).isEqualTo("CLOSED");
	}

	@Test
	@DisplayName("V27: 정원을 넘긴 크루도 CLOSED로 되채운다")
	void overfullCrew_backfilledClosed() {
		assertThat(joinStatusOf("CREW-OVER")).isEqualTo("CLOSED");
	}

	@Test
	@DisplayName("V27: 자리가 남은 모집중 크루는 OPEN으로 남는다")
	void crewWithRoom_staysOpen() {
		assertThat(joinStatusOf("CREW-ROOM")).isEqualTo("OPEN");
	}

	@Test
	@DisplayName("V27: 자리가 남은 진행중 크루는 OPEN으로 남는다")
	void activeCrewWithRoom_staysOpen() {
		assertThat(joinStatusOf("CREW-LIVE")).isEqualTo("OPEN");
	}

	@Test
	@DisplayName("V27: 종료된 크루는 자리가 남아도 CLOSED로 되채운다")
	void completedCrewWithRoom_backfilledClosed() {
		assertThat(joinStatusOf("CREW-DONE")).isEqualTo("CLOSED");
	}

	@Test
	@DisplayName("V27: join_status를 생략한 INSERT는 OPEN이 된다")
	void insertWithoutJoinStatus_defaultsToOpen() {
		insertCrew("CREW-DFLT", "DFLT01", "RECRUITING", 5, 1);

		assertThat(joinStatusOf("CREW-DFLT")).isEqualTo("OPEN");
	}

	private static FluentConfiguration flyway() {
		return Flyway.configure()
				.dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
				.locations("classpath:db/migration");
	}

	/** V26 스키마에서 NOT NULL이고 기본값이 없는 컬럼만 채운다 — join_status는 V26에 없고 V27 뒤에도 생략한다 */
	private static void insertCrew(String id, String inviteCode, String status, int maxMembers,
			int currentMembers) {
		jdbc.update("INSERT INTO crews (id, creator_id, name, goal, verification_content, verification_type, "
				+ "max_members, current_members, status, start_date, end_date, allow_late_join, "
				+ "invite_code, created_at) "
				+ "VALUES (?, 'creator', 'crew', 'goal', 'content', 'TEXT', ?, ?, ?, "
				+ "CURRENT_DATE + 1, CURRENT_DATE + 30, false, ?, now())",
				id, maxMembers, currentMembers, status, inviteCode);
	}

	private static String joinStatusOf(String crewId) {
		return jdbc.queryForObject("SELECT join_status FROM crews WHERE id = ?", String.class, crewId);
	}

	private static int joinStatusColumnCount() {
		return jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns "
				+ "WHERE table_name = 'crews' AND column_name = 'join_status'", Integer.class);
	}
}
