package com.triagain.crew.infra;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;

import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.triagain.crew.domain.vo.CrewCategory;
import com.triagain.crew.domain.vo.CrewStatus;
import com.triagain.crew.domain.vo.CrewVisibility;

public interface CrewJpaRepository extends JpaRepository<CrewJpaEntity, String> {

	/** 비관적 락으로 크루 조회 — 동시 참여 시 정원 초과 방지 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("SELECT c FROM CrewJpaEntity c WHERE c.id = :id")
	Optional<CrewJpaEntity> findByIdWithLock(@Param("id") String id);

	/** 초대코드로 크루 조회 */
	Optional<CrewJpaEntity> findByInviteCode(String inviteCode);

	/** 기간 만료된 특정 상태 크루 조회 — 크루 종료 스케줄러에서 사용 */
	List<CrewJpaEntity> findAllByStatusAndEndDateBefore(CrewStatus status, LocalDate date);

	/** 시작일 도래한 특정 상태 크루 조회 — 서버 시작 시 활성화 보정에 사용 */
	List<CrewJpaEntity> findAllByStatusAndStartDateLessThanEqual(CrewStatus status, LocalDate date);

	/** 낙관적 락 — version 일치 + 가입 상태 OPEN일 때만 current_members 갱신 + version 증가 */
	@Modifying
	@Query("UPDATE CrewJpaEntity c SET c.currentMembers = :currentMembers, c.version = c.version + 1 "
			+ "WHERE c.id = :id AND c.version = :version AND c.joinStatus = 'OPEN'")
	int updateCurrentMembersWithVersion(
			@Param("id") String id,
			@Param("currentMembers") int currentMembers,
			@Param("version") Long version);

	/** 크루 상태 전환 — 기대 상태가 일치하는 행의 상태만 갱신 */
	@Modifying
	@Query("UPDATE CrewJpaEntity c SET c.status = :nextStatus WHERE c.id = :id AND c.status = :expectedStatus")
	int updateStatusIfUnchanged(@Param("id") String id,
			@Param("expectedStatus") CrewStatus expectedStatus, @Param("nextStatus") CrewStatus nextStatus);

	/**
	 * 조건부 원자적 멤버 수 증가 — current_members < max_members 조건부 +1. join_status는 보지 않는다.
	 * Redis worker 영속화가 사용한다(테스트 데이터 준비에도 쓰임). CONDITIONAL 가입은 incrementMembersIfOpen을 쓴다.
	 */
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query(value = "UPDATE crews SET current_members = current_members + 1 "
			+ "WHERE id = :id AND current_members < max_members", nativeQuery = true)
	int incrementMembersIfNotFull(@Param("id") String id);

	/**
	 * 조건부 원자적 가입 — 자리·가입 상태·단계 조건으로 +1, 마지막 자리를 채우면 같은 문장에서 CLOSED.
	 * SET의 식은 모두 갱신 전 값을 본다: current_members + 1 = 가입 뒤 인원.
	 */
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query(value = "UPDATE crews SET current_members = current_members + 1, "
			+ "join_status = CASE WHEN current_members + 1 >= max_members THEN 'CLOSED' ELSE join_status END "
			+ "WHERE id = :id AND current_members < max_members AND join_status = 'OPEN' "
			+ "AND (status = 'RECRUITING' OR (status = 'ACTIVE' AND allow_late_join = true))",
			nativeQuery = true)
	int incrementMembersIfOpen(@Param("id") String id);

	/** 인원을 저장한 뒤 정원에 도달했으면 닫는다 — 비관·낙관 가입이 같은 트랜잭션에서 호출 */
	@Modifying(flushAutomatically = true)
	@Query(value = "UPDATE crews SET join_status = 'CLOSED' "
			+ "WHERE id = :id AND current_members >= max_members AND join_status = 'OPEN'",
			nativeQuery = true)
	int closeJoinIfFull(@Param("id") String id);

	/** 크루장의 가입 상태 열기·닫기 — 가입 상태만 갱신하는 전용 UPDATE (크루 전체 저장은 이 컬럼을 쓰지 않는다) */
	@Modifying(flushAutomatically = true)
	@Query(value = "UPDATE crews SET join_status = :status WHERE id = :id", nativeQuery = true)
	int updateJoinStatus(@Param("id") String id, @Param("status") String status);

	/** 공개 크루 검색 — 키워드/카테고리 필터 + 상태 조건 */
	@Query("SELECT c FROM CrewJpaEntity c WHERE c.visibility = :visibility "
			+ "AND (c.status = 'RECRUITING' "
			+ "OR (c.status = 'ACTIVE' AND c.allowLateJoin = true AND c.endDate >= :minEndDate)) "
			+ "AND (:keyword IS NULL OR LOWER(c.name) LIKE :keyword ESCAPE '\\' "
			+ "OR LOWER(c.goal) LIKE :keyword ESCAPE '\\') "
			+ "AND (:category IS NULL OR c.category = :category) "
			+ "ORDER BY c.createdAt DESC")
	Slice<CrewJpaEntity> searchPublicCrews(
			@Param("visibility") CrewVisibility visibility,
			@Param("keyword") String keyword,
			@Param("category") CrewCategory category,
			@Param("minEndDate") LocalDate minEndDate,
			Pageable pageable
	);
}
