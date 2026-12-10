package com.triagain.crew.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import com.triagain.crew.domain.model.Crew;
import com.triagain.crew.domain.vo.CrewCategory;
import com.triagain.crew.domain.vo.CrewJoinStatus;
import com.triagain.crew.domain.vo.CrewStatus;
import com.triagain.crew.domain.vo.CrewVisibility;
import com.triagain.crew.domain.vo.VerificationType;
import com.triagain.crew.port.in.SearchCrewsUseCase.SearchCrewsQuery;
import com.triagain.crew.port.in.SearchCrewsUseCase.SearchCrewsResult;
import com.triagain.crew.port.out.CrewRepositoryPort;
import com.triagain.crew.port.out.CrewRepositoryPort.CrewSearchPage;

@ExtendWith(MockitoExtension.class)
class SearchCrewsServiceTest {

	@Mock
	private CrewRepositoryPort crewRepositoryPort;

	@InjectMocks
	private SearchCrewsService searchCrewsService;

	@Nested
	@DisplayName("키워드 검색")
	class KeywordSearch {

		@Test
		@DisplayName("키워드로 공개 크루를 검색하면 결과가 반환된다")
		void searchByKeyword_returnsResults() {
			// Given
			ReflectionTestUtils.setField(searchCrewsService, "minRemainingDays", 6);
			Crew crew = publicCrew("CREW-1", "운동 크루", CrewCategory.EXERCISE);
			given(crewRepositoryPort.searchPublicCrews(eq("운동"), any(), any(), eq(0), eq(20)))
					.willReturn(new CrewSearchPage(List.of(crew), false));

			SearchCrewsQuery query = new SearchCrewsQuery("운동", null, 0, 20);

			// When
			SearchCrewsResult result = searchCrewsService.searchCrews(query);

			// Then
			assertThat(result.crews()).hasSize(1);
			assertThat(result.crews().get(0).name()).isEqualTo("운동 크루");
			assertThat(result.hasNext()).isFalse();
		}

		@Test
		@DisplayName("카테고리 필터로 검색하면 해당 카테고리만 반환된다")
		void searchByCategory_returnsFiltered() {
			// Given
			ReflectionTestUtils.setField(searchCrewsService, "minRemainingDays", 6);
			Crew crew = publicCrew("CREW-1", "스터디 크루", CrewCategory.STUDY);
			given(crewRepositoryPort.searchPublicCrews(any(), eq(CrewCategory.STUDY), any(), eq(0), eq(20)))
					.willReturn(new CrewSearchPage(List.of(crew), false));

			SearchCrewsQuery query = new SearchCrewsQuery(null, CrewCategory.STUDY, 0, 20);

			// When
			SearchCrewsResult result = searchCrewsService.searchCrews(query);

			// Then
			assertThat(result.crews()).hasSize(1);
			assertThat(result.crews().get(0).category()).isEqualTo(CrewCategory.STUDY);
		}

		@Test
		@DisplayName("검색 결과 항목은 크루의 가입 상태를 그대로 싣는다")
		void searchResults_carryCrewJoinStatus() {
			// Given
			ReflectionTestUtils.setField(searchCrewsService, "minRemainingDays", 6);
			List<Crew> crews = List.of(
					publicCrew("CREW-1", "열린 크루", CrewCategory.ETC, CrewJoinStatus.OPEN),
					publicCrew("CREW-2", "닫힌 크루", CrewCategory.ETC, CrewJoinStatus.CLOSED)
			);
			given(crewRepositoryPort.searchPublicCrews(any(), any(), any(), eq(0), eq(20)))
					.willReturn(new CrewSearchPage(crews, false));

			// When
			SearchCrewsResult result = searchCrewsService.searchCrews(new SearchCrewsQuery(null, null, 0, 20));

			// Then
			assertThat(result.crews()).extracting(item -> item.id(), item -> item.joinStatus())
					.containsExactly(tuple("CREW-1", CrewJoinStatus.OPEN), tuple("CREW-2", CrewJoinStatus.CLOSED));
		}

		@Test
		@DisplayName("결과가 없으면 빈 리스트가 반환된다")
		void searchNoResults_returnsEmpty() {
			// Given
			ReflectionTestUtils.setField(searchCrewsService, "minRemainingDays", 6);
			given(crewRepositoryPort.searchPublicCrews(any(), any(), any(), anyInt(), anyInt()))
					.willReturn(new CrewSearchPage(Collections.emptyList(), false));

			SearchCrewsQuery query = new SearchCrewsQuery("존재하지않는크루", null, 0, 20);

			// When
			SearchCrewsResult result = searchCrewsService.searchCrews(query);

			// Then
			assertThat(result.crews()).isEmpty();
			assertThat(result.hasNext()).isFalse();
		}
	}

	@Nested
	@DisplayName("페이지네이션")
	class Pagination {

		@Test
		@DisplayName("다음 페이지가 존재하면 hasNext가 true이다")
		void hasNext_whenMoreResults() {
			// Given
			ReflectionTestUtils.setField(searchCrewsService, "minRemainingDays", 6);
			List<Crew> crews = List.of(
					publicCrew("CREW-1", "크루1", CrewCategory.ETC),
					publicCrew("CREW-2", "크루2", CrewCategory.ETC)
			);
			given(crewRepositoryPort.searchPublicCrews(any(), any(), any(), eq(0), eq(2)))
					.willReturn(new CrewSearchPage(crews, true));

			SearchCrewsQuery query = new SearchCrewsQuery(null, null, 0, 2);

			// When
			SearchCrewsResult result = searchCrewsService.searchCrews(query);

			// Then
			assertThat(result.crews()).hasSize(2);
			assertThat(result.hasNext()).isTrue();
		}

		@Test
		@DisplayName("결과가 size 이하이면 hasNext가 false이다")
		void noHasNext_whenExactResults() {
			// Given
			ReflectionTestUtils.setField(searchCrewsService, "minRemainingDays", 6);
			List<Crew> crews = List.of(
					publicCrew("CREW-1", "크루1", CrewCategory.ETC)
			);
			given(crewRepositoryPort.searchPublicCrews(any(), any(), any(), eq(0), eq(20)))
					.willReturn(new CrewSearchPage(crews, false));

			SearchCrewsQuery query = new SearchCrewsQuery(null, null, 0, 20);

			// When
			SearchCrewsResult result = searchCrewsService.searchCrews(query);

			// Then
			assertThat(result.crews()).hasSize(1);
			assertThat(result.hasNext()).isFalse();
		}
	}

	// --- 헬퍼 메서드 ---

	private static Crew publicCrew(String id, String name, CrewCategory category) {
		return publicCrew(id, name, category, CrewJoinStatus.OPEN);
	}

	private static Crew publicCrew(String id, String name, CrewCategory category, CrewJoinStatus joinStatus) {
		return Crew.of(id, "creator-1", name, "목표",
				"인증 내용", VerificationType.TEXT, 10, 1, CrewStatus.RECRUITING,
				LocalDate.now().plusDays(1), LocalDate.now().plusDays(30), true,
				"ABC123", LocalDateTime.now(), LocalTime.of(23, 59, 59),
				category, CrewVisibility.PUBLIC, joinStatus, 0L, Collections.emptyList());
	}
}
