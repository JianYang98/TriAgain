package com.triagain.crew.api;

import java.util.List;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.triagain.common.auth.AuthenticatedUser;
import com.triagain.common.response.ApiResponse;
import com.triagain.crew.domain.vo.CrewCategory;
import com.triagain.crew.port.in.ChangeJoinStatusUseCase;
import com.triagain.crew.port.in.ChangeJoinStatusUseCase.ChangeJoinStatusCommand;
import com.triagain.crew.port.in.ChangeJoinStatusUseCase.ChangeJoinStatusResult;
import com.triagain.crew.port.in.CreateCrewUseCase;
import com.triagain.crew.port.in.CreateCrewUseCase.CreateCrewCommand;
import com.triagain.crew.port.in.CreateCrewUseCase.CreateCrewResult;
import com.triagain.crew.port.in.DeleteCrewUseCase;
import com.triagain.crew.port.in.EditCrewUseCase;
import com.triagain.crew.port.in.EditCrewUseCase.EditCrewCommand;
import com.triagain.crew.port.in.EditCrewUseCase.EditCrewResult;
import com.triagain.crew.port.in.GetCrewByInviteCodeUseCase;
import com.triagain.crew.port.in.GetCrewByInviteCodeUseCase.CrewInvitePreviewResult;
import com.triagain.crew.port.in.GetCrewPreviewUseCase;
import com.triagain.crew.port.in.GetCrewUseCase;
import com.triagain.crew.port.in.GetCrewUseCase.CrewDetailResult;
import com.triagain.crew.port.in.GetMyCrewsUseCase;
import com.triagain.crew.port.in.GetMyCrewsUseCase.CrewSummaryResult;
import com.triagain.crew.port.in.JoinCrewByInviteCodeUseCase;
import com.triagain.crew.port.in.JoinCrewByInviteCodeUseCase.JoinByInviteCodeCommand;
import com.triagain.crew.port.in.JoinCrewByInviteCodeUseCase.JoinByInviteCodeResult;
import com.triagain.crew.port.in.JoinCrewUseCase;
import com.triagain.crew.port.in.JoinCrewUseCase.JoinCrewCommand;
import com.triagain.crew.port.in.JoinCrewUseCase.JoinCrewResult;
import com.triagain.crew.port.in.LeaveCrewUseCase;
import com.triagain.crew.port.in.SearchCrewsUseCase;
import com.triagain.crew.port.in.SearchCrewsUseCase.SearchCrewsQuery;
import com.triagain.crew.port.in.SearchCrewsUseCase.SearchCrewsResult;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/crews")
@RequiredArgsConstructor
public class CrewController {

	private final CreateCrewUseCase createCrewUseCase;
	private final EditCrewUseCase editCrewUseCase;
	private final ChangeJoinStatusUseCase changeJoinStatusUseCase;
	private final DeleteCrewUseCase deleteCrewUseCase;
	private final LeaveCrewUseCase leaveCrewUseCase;
	private final JoinCrewByInviteCodeUseCase joinCrewByInviteCodeUseCase;
	private final GetMyCrewsUseCase getMyCrewsUseCase;
	private final GetCrewUseCase getCrewUseCase;
	private final GetCrewByInviteCodeUseCase getCrewByInviteCodeUseCase;
	private final GetCrewPreviewUseCase getCrewPreviewUseCase;
	private final SearchCrewsUseCase searchCrewsUseCase;
	private final JoinCrewUseCase joinCrewUseCase;

	/** 크루 생성 API — POST /crews */
	@PostMapping
	public ResponseEntity<ApiResponse<CreateCrewResult>> createCrew(
			@AuthenticatedUser String userId,
			@Valid @RequestBody CreateCrewRequest request
	) {

		CreateCrewCommand command = new CreateCrewCommand(
				userId,
				request.name(),
				request.goal(),
				request.verificationContent(),
				request.verificationType(),
				request.maxMembers(),
				request.startDate(),
				request.endDate(),
				request.allowLateJoin(),
				request.deadlineTime(),
				request.category(),
				request.visibility()
		);

		CreateCrewResult result = createCrewUseCase.createCrew(command);

		return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(result));
	}

	/** 초대코드로 크루 참여 API — POST /crews/join */
	@PostMapping("/join")
	public ResponseEntity<ApiResponse<JoinByInviteCodeResult>> joinByInviteCode(
			@AuthenticatedUser String userId,
			@Valid @RequestBody JoinCrewRequest request
	) {
		JoinByInviteCodeCommand command = new JoinByInviteCodeCommand(userId, request.inviteCode());

		JoinByInviteCodeResult result = joinCrewByInviteCodeUseCase.joinByInviteCode(command);

		return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(result));
	}

	/** 내 크루 목록 조회 API — GET /crews */
	@GetMapping
	public ResponseEntity<ApiResponse<List<CrewSummaryResult>>> getMyCrews(
			@AuthenticatedUser String userId
	) {
		List<CrewSummaryResult> result = getMyCrewsUseCase.getMyCrews(userId);

		return ResponseEntity.ok(ApiResponse.ok(result));
	}

	/** 초대코드로 크루 미리보기 API — GET /crews/invite/{inviteCode} */
	@GetMapping("/invite/{inviteCode}")
	public ResponseEntity<ApiResponse<CrewInvitePreviewResult>> getCrewByInviteCode(
			@AuthenticatedUser String userId,
			@PathVariable String inviteCode
	) {
		CrewInvitePreviewResult result = getCrewByInviteCodeUseCase.getByInviteCode(inviteCode, userId);

		return ResponseEntity.ok(ApiResponse.ok(result));
	}

	/** 공개 크루 미리보기 API — GET /crews/{crewId}/preview */
	@GetMapping("/{crewId}/preview")
	public ResponseEntity<ApiResponse<CrewInvitePreviewResult>> getCrewPreview(
			@AuthenticatedUser String userId,
			@PathVariable String crewId
	) {
		CrewInvitePreviewResult result = getCrewPreviewUseCase.getCrewPreview(crewId, userId);
		return ResponseEntity.ok(ApiResponse.ok(result));
	}

	/** 크루 상세 조회 API — GET /crews/{crewId} */
	@GetMapping("/{crewId}")
	public ResponseEntity<ApiResponse<CrewDetailResult>> getCrew(
			@AuthenticatedUser String userId,
			@PathVariable String crewId
	) {
		CrewDetailResult result = getCrewUseCase.getCrew(crewId, userId);

		return ResponseEntity.ok(ApiResponse.ok(result));
	}

	/** 크루 수정 API — PATCH /crews/{crewId} */
	@PatchMapping("/{crewId}")
	public ResponseEntity<ApiResponse<EditCrewResult>> editCrew(
			@AuthenticatedUser String userId,
			@PathVariable String crewId,
			@Valid @RequestBody EditCrewRequest request
	) {
		EditCrewCommand command = new EditCrewCommand(
				userId, crewId, request.name(), request.goal(), request.verificationContent(),
				request.category(), request.visibility()
		);

		EditCrewResult result = editCrewUseCase.editCrew(command);

		return ResponseEntity.ok(ApiResponse.ok(result));
	}

	/** 크루 가입 상태 열기·닫기 API — PATCH /crews/{crewId}/join-status */
	@PatchMapping("/{crewId}/join-status")
	public ResponseEntity<ApiResponse<ChangeJoinStatusResult>> changeJoinStatus(
			@AuthenticatedUser String userId,
			@PathVariable String crewId,
			@Valid @RequestBody ChangeJoinStatusRequest request
	) {
		ChangeJoinStatusCommand command = new ChangeJoinStatusCommand(userId, crewId, request.joinStatus());

		ChangeJoinStatusResult result = changeJoinStatusUseCase.changeJoinStatus(command);

		return ResponseEntity.ok(ApiResponse.ok(result));
	}

	/** 크루 검색 API — GET /crews/search (permitAll) */
	@GetMapping("/search")
	public ResponseEntity<ApiResponse<SearchCrewsResult>> searchCrews(
			@RequestParam(required = false) String keyword,
			@RequestParam(required = false) CrewCategory category,
			@RequestParam(defaultValue = "0") int page,
			@RequestParam(defaultValue = "20") int size
	) {
		SearchCrewsQuery query = new SearchCrewsQuery(keyword, category, page, size);
		SearchCrewsResult result = searchCrewsUseCase.searchCrews(query);

		return ResponseEntity.ok(ApiResponse.ok(result));
	}

	/** 공개 크루 직접 가입 API — POST /crews/{crewId}/join */
	@PostMapping("/{crewId}/join")
	public ResponseEntity<ApiResponse<JoinCrewResult>> joinCrew(
			@AuthenticatedUser String userId,
			@PathVariable String crewId
	) {
		JoinCrewResult result = joinCrewUseCase.joinCrew(new JoinCrewCommand(userId, crewId));

		return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(result));
	}

	/** 크루 삭제 API — DELETE /crews/{crewId} */
	@DeleteMapping("/{crewId}")
	public ResponseEntity<Void> deleteCrew(
			@AuthenticatedUser String userId,
			@PathVariable String crewId
	) {
		deleteCrewUseCase.deleteCrew(crewId, userId);

		return ResponseEntity.noContent().build();
	}

	/** 크루 탈퇴 API — DELETE /crews/{crewId}/members/me */
	@DeleteMapping("/{crewId}/members/me")
	public ResponseEntity<Void> leaveCrew(
			@AuthenticatedUser String userId,
			@PathVariable String crewId
	) {
		leaveCrewUseCase.leaveCrew(crewId, userId);

		return ResponseEntity.noContent().build();
	}
}
