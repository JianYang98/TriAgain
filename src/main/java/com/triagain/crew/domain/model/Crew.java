package com.triagain.crew.domain.model;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import com.triagain.common.exception.BusinessException;
import com.triagain.common.exception.ErrorCode;
import com.triagain.common.util.IdGenerator;
import com.triagain.crew.domain.vo.CrewCategory;
import com.triagain.crew.domain.vo.CrewJoinStatus;
import com.triagain.crew.domain.vo.CrewStatus;
import com.triagain.crew.domain.vo.CrewVisibility;
import com.triagain.crew.domain.vo.VerificationType;

public class Crew {

	public static final LocalTime DEFAULT_DEADLINE_TIME = LocalTime.of(23, 59, 59);
	public static final String INVITE_CODE_CHARS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";

	private final String id;
	private final String creatorId;
	private String name;
	private String goal;
	private String verificationContent;
	private final VerificationType verificationType;
	private final int maxMembers;
	private int currentMembers;
	private CrewStatus status;
	private final LocalDate startDate;
	private final LocalDate endDate;
	private final boolean allowLateJoin;
	private final String inviteCode;
	private final LocalDateTime createdAt;
	private final LocalTime deadlineTime;
	private CrewCategory category;
	private CrewVisibility visibility;
	private final CrewJoinStatus joinStatus;
	private final Long version;
	private final List<CrewMember> members;

	private Crew(String id, String creatorId, String name, String goal,
				String verificationContent,
				VerificationType verificationType, int maxMembers,
				int currentMembers, CrewStatus status, LocalDate startDate,
				LocalDate endDate, boolean allowLateJoin,
				String inviteCode, LocalDateTime createdAt,
				LocalTime deadlineTime, CrewCategory category,
				CrewVisibility visibility, CrewJoinStatus joinStatus, Long version,
				List<CrewMember> members) {
		this.id = id;
		this.creatorId = creatorId;
		this.name = name;
		this.goal = goal;
		this.verificationContent = verificationContent;
		this.verificationType = verificationType;
		this.maxMembers = maxMembers;
		this.currentMembers = currentMembers;
		this.status = status;
		this.startDate = startDate;
		this.endDate = endDate;
		this.allowLateJoin = allowLateJoin;
		this.inviteCode = inviteCode;
		this.createdAt = createdAt;
		this.deadlineTime = deadlineTime;
		this.category = category;
		this.visibility = visibility;
		this.joinStatus = joinStatus;
		this.version = version;
		this.members = new ArrayList<>(members);
	}

	/** 새 크루 생성 — 크루장 ID와 설정값으로 초기화 */
	public static Crew create(String creatorId, String name, String goal,
							String verificationContent,
							VerificationType verificationType,
							int maxMembers,
							LocalDate startDate, LocalDate endDate,
							boolean allowLateJoin, LocalTime deadlineTime,
							CrewCategory category, CrewVisibility visibility) {
		Objects.requireNonNull(category, "category must not be null");
		validateMaxMembers(maxMembers);
		validateDates(startDate, endDate);

		String crewId = IdGenerator.generate("CREW");
		CrewMember leader = CrewMember.createLeader(creatorId, crewId);

		return new Crew(
				crewId,
				creatorId,
				name,
				goal,
				verificationContent,
				verificationType,
				maxMembers,
				1,
				CrewStatus.RECRUITING,
				startDate,
				endDate,
				allowLateJoin,
				generateInviteCode(),
				LocalDateTime.now(),
				deadlineTime != null ? deadlineTime : DEFAULT_DEADLINE_TIME,
				category,
				visibility != null ? visibility : CrewVisibility.PRIVATE,
				CrewJoinStatus.OPEN,
				0L,
				List.of(leader)
		);
	}

	/** 영속 데이터로 크루 복원 — DB 조회 결과를 도메인 객체로 변환 */
	public static Crew of(String id, String creatorId, String name, String goal,
						String verificationContent,
						VerificationType verificationType, int maxMembers,
						int currentMembers, CrewStatus status, LocalDate startDate,
						LocalDate endDate, boolean allowLateJoin,
						String inviteCode, LocalDateTime createdAt,
						LocalTime deadlineTime, CrewCategory category,
						CrewVisibility visibility, CrewJoinStatus joinStatus, Long version,
						List<CrewMember> members) {
		return new Crew(id, creatorId, name, goal, verificationContent, verificationType,
				maxMembers, currentMembers, status, startDate,
				endDate, allowLateJoin, inviteCode, createdAt,
				deadlineTime, category, visibility, joinStatus, version, members);
	}

	/**
	 * 단계·기한·가입 상태만 검증 — 정원·중복 판단 및 멤버 변경 없이 재사용.
	 * 가입 상태는 닫혀 있고 자리가 남았을 때만 거절한다(꽉 찬 크루는 정원 오류 CR002가 맡는다).
	 */
	public void validateJoinable() {
		if (!isJoinableStatus()) {
			throw new BusinessException(ErrorCode.CREW_NOT_RECRUITING);
		}
		if (isJoinDeadlinePassed()) {
			throw new BusinessException(ErrorCode.CREW_JOIN_DEADLINE_PASSED);
		}
		if (joinStatus == CrewJoinStatus.CLOSED && !isFull()) {
			throw new BusinessException(ErrorCode.CREW_JOIN_CLOSED);
		}
	}

	/** 크루장의 가입 상태 열기·닫기 검증 — 단계 → 가입 기한 → 정원 순으로 검사만 하고 상태는 바꾸지 않는다 */
	public void validateJoinStatusChange() {
		if (!isJoinableStatus()) {
			throw new BusinessException(ErrorCode.CREW_NOT_RECRUITING);
		}
		if (isJoinDeadlinePassed()) {
			throw new BusinessException(ErrorCode.CREW_JOIN_DEADLINE_PASSED);
		}
		if (isFull()) {
			throw new BusinessException(ErrorCode.CREW_FULL);
		}
	}

	/** 조건부 UPDATE 전략용 멤버 추가 — 정원은 DB predicate, 단계·기한·가입 상태·중복은 도메인에서 검증 */
	public CrewMember addMemberSkipCapacityCheck(String userId) {
		return addMemberForConditional(userId, false);
	}

	/** 공개 CONDITIONAL 가입의 매진 사전 검사 — 최종 정원 보호는 여전히 DB UPDATE가 담당한다. */
	public CrewMember addMemberWithCapacityPrecheck(String userId) {
		return addMemberForConditional(userId, true);
	}

	private CrewMember addMemberForConditional(String userId, boolean checkCapacity) {
		validateJoinable();
		if (isAlreadyMember(userId)) {
			throw new BusinessException(ErrorCode.CREW_ALREADY_JOINED);
		}
		if (checkCapacity && isFull()) {
			throw new BusinessException(ErrorCode.CREW_FULL);
		}
		CrewMember member = CrewMember.createMember(userId, this.id);
		this.members.add(member);
		this.currentMembers++;
		return member;
	}

	/** 멤버 추가 — 정원·단계·기한·가입 상태 검증 후 멤버 등록 */
	public CrewMember addMember(String userId) {
		if (isFull()) {
			throw new BusinessException(ErrorCode.CREW_FULL);
		}
		validateJoinable();
		if (isAlreadyMember(userId)) {
			throw new BusinessException(ErrorCode.CREW_ALREADY_JOINED);
		}

		CrewMember member = CrewMember.createMember(userId, this.id);
		this.members.add(member);
		this.currentMembers++;
		return member;
	}

	/** 크루 정보 수정 — RECRUITING 상태에서 LEADER만 호출 */
	public void update(String name, String goal, String verificationContent,
					CrewCategory category, CrewVisibility visibility) {
		if (this.status != CrewStatus.RECRUITING) {
			throw new BusinessException(ErrorCode.CREW_NOT_RECRUITING);
		}
		if (name != null) {
			this.name = name;
		}
		if (goal != null) {
			this.goal = goal;
		}
		if (verificationContent != null) {
			this.verificationContent = verificationContent;
		}
		if (category != null) {
			this.category = category;
		}
		if (visibility != null) {
			this.visibility = visibility;
		}
	}

	/** 멤버 제거 — RECRUITING은 무조건, ACTIVE는 챌린지 미시작 멤버만 탈퇴 가능 */
	public void removeMember(String userId, boolean hasStartedChallenge) {
		CrewMember member = findMemberByUserId(userId);
		if (member.isLeader()) {
			throw new BusinessException(ErrorCode.LEADER_CANNOT_LEAVE);
		}

		if (this.status == CrewStatus.RECRUITING) {
			// RECRUITING: 무조건 탈퇴 가능
		} else if (this.status == CrewStatus.ACTIVE && !hasStartedChallenge) {
			// ACTIVE + 챌린지 미시작: 탈퇴 가능
		} else {
			throw new BusinessException(ErrorCode.CANNOT_LEAVE_ACTIVE_CREW);
		}

		this.members.remove(member);
		this.currentMembers--;
	}

	/** 유저 ID로 멤버 조회 — 존재하지 않으면 예외 */
	public CrewMember findMemberByUserId(String userId) {
		return this.members.stream()
				.filter(m -> m.getUserId().equals(userId))
				.findFirst()
				.orElseThrow(() -> new BusinessException(ErrorCode.CREW_MEMBER_NOT_FOUND));
	}

	/** 삭제 가능 여부 검증 — RECRUITING 또는 ACTIVE(크루 챌린지 0건), 멤버 1명(리더만) */
	public void validateDeletable(boolean hasStartedChallenge) {
		boolean recruiting = this.status == CrewStatus.RECRUITING;
		boolean activeNoChal = this.status == CrewStatus.ACTIVE && !hasStartedChallenge;
		if (!recruiting && !activeNoChal) {
			throw new BusinessException(ErrorCode.CANNOT_DELETE_STARTED_CREW);
		}
		if (this.currentMembers > 1) {
			throw new BusinessException(ErrorCode.CREW_HAS_MEMBERS);
		}
	}

	/** 정원 초과 여부 확인 — 참여 가능 판단에 사용 */
	public boolean isFull() {
		return this.currentMembers >= this.maxMembers;
	}

	/** 참여 가능 상태 확인 — 모집 중이고 정원 미달인지 판단 */
	public boolean canJoin() {
		return !isFull() && isJoinableStatus();
	}

	/** 참여 상태 확인 - 불가 **/
	public boolean canNotJoin() {
		return !canJoin();
	}

	/**
	 * 가입 가능 상태 여부 — 정원과 무관하게 모집 상태만 판정.
	 * 조건부 전략: 정원은 DB가 판정하므로 isFull을 제외한 상태 검증에 사용.
	 */
	private boolean isJoinableStatus() {
		if (status == CrewStatus.RECRUITING) {
			return true;
		}
		return status == CrewStatus.ACTIVE && allowLateJoin;
	}

	/** 가입 상태가 열려 있는지 확인 — 미리보기 가입 불가 사유 계산에 사용 */
	public boolean isJoinOpen() {
		return this.joinStatus == CrewJoinStatus.OPEN;
	}

	/** 참여 마감 여부 확인 — 시작일 이후 늦은 참여 차단에 사용 */
	public boolean isJoinDeadlinePassed() {
		return LocalDate.now().isAfter(endDate.minusDays(3));
	}

	/** 크루 활성화 — RECRUITING → ACTIVE 상태 전환 */
	public void activate() {
		if (this.status != CrewStatus.RECRUITING) {
			throw new BusinessException(ErrorCode.CREW_NOT_RECRUITING);
		}
		this.status = CrewStatus.ACTIVE;
	}

	/** 크루 종료 — ACTIVE → COMPLETED 상태 전환 */
	public void complete() {
		if (this.status != CrewStatus.ACTIVE) {
			throw new BusinessException(ErrorCode.CREW_NOT_ACTIVE);
		}
		this.status = CrewStatus.COMPLETED;
	}

	private boolean isAlreadyMember(String userId) {
		return this.members.stream()
				.anyMatch(m -> m.getUserId().equals(userId));
	}

	private static void validateMaxMembers(int maxMembers) {
		if (maxMembers < 1 || maxMembers > 10) {
			throw new BusinessException(ErrorCode.INVALID_MAX_MEMBERS);
		}
	}

	private static void validateDates(LocalDate startDate, LocalDate endDate) {
		if (!startDate.isAfter(LocalDate.now())) {
			throw new BusinessException(ErrorCode.INVALID_START_DATE);
		}
		if (!endDate.isAfter(startDate)) {
			throw new BusinessException(ErrorCode.INVALID_END_DATE);
		}
		if (endDate.isBefore(startDate.plusDays(6))) {
			throw new BusinessException(ErrorCode.CREW_DURATION_TOO_SHORT);
		}
	}

	/**
	 * 초대코드 생성 — {@code crews.invite_code} 는 {@code VARCHAR(6)} + {@code uk_crews_invite_code UNIQUE} 다.
	 * 길이·알파벳이 계약이라 테스트도 이 메서드를 쓴다(사본을 만들지 마라 — 2026-08-07 이전엔 6벌이 있었다).
	 */
	public static String generateInviteCode() {
		StringBuilder code = new StringBuilder(6);
		for (int i = 0; i < 6; i++) {
			int index = (int) (Math.random() * INVITE_CODE_CHARS.length());
			code.append(INVITE_CODE_CHARS.charAt(index));
		}
		return code.toString();
	}

	public String getId() {
		return id;
	}

	public String getCreatorId() {
		return creatorId;
	}

	public String getName() {
		return name;
	}

	public String getGoal() {
		return goal;
	}

	public String getVerificationContent() {
		return verificationContent;
	}

	public VerificationType getVerificationType() {
		return verificationType;
	}

	public int getMaxMembers() {
		return maxMembers;
	}

	public int getCurrentMembers() {
		return currentMembers;
	}

	public CrewStatus getStatus() {
		return status;
	}

	public LocalDate getStartDate() {
		return startDate;
	}

	public LocalDate getEndDate() {
		return endDate;
	}

	public boolean isAllowLateJoin() {
		return allowLateJoin;
	}

	public String getInviteCode() {
		return inviteCode;
	}

	public LocalDateTime getCreatedAt() {
		return createdAt;
	}

	public LocalTime getDeadlineTime() {
		return deadlineTime;
	}

	public CrewCategory getCategory() {
		return category;
	}

	public CrewVisibility getVisibility() {
		return visibility;
	}

	public CrewJoinStatus getJoinStatus() {
		return joinStatus;
	}

	public Long getVersion() {
		return version;
	}

	/** 공개 크루 여부 확인 — 크루 검색/직접 가입 판단에 사용 */
	public boolean isPublic() {
		return this.visibility == CrewVisibility.PUBLIC;
	}

	public List<CrewMember> getMembers() {
		return Collections.unmodifiableList(members);
	}
}
