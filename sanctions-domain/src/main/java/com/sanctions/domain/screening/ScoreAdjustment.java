package com.sanctions.domain.screening;

import java.io.Serializable;

public record ScoreAdjustment(
        String code,
        double delta,
        String detail
) implements Serializable {}
