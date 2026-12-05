package com.triagain.crew.api;

import jakarta.validation.constraints.NotNull;

import com.triagain.crew.domain.vo.CrewJoinStatus;

public record ChangeJoinStatusRequest(
		@NotNull CrewJoinStatus joinStatus) {}
