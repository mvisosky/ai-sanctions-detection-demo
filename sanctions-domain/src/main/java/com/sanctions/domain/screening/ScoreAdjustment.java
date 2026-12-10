package com.sanctions.domain.screening;

import java.util.List;

public record ScoreAdjustment(
        String code,
        double delta,
        String detail
) {}
