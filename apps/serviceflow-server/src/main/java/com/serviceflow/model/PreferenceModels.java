package com.serviceflow.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public final class PreferenceModels {
    private PreferenceModels() {}

    public enum Kind {
        BRAND,
        CATEGORY,
        SCREEN
    }

    public enum Screen {
        SMALL,
        LARGE
    }

    public record Edit(Kind kind, String value) {}

    public record Stored(Kind kind, String value, String sourceEventId, Instant updatedAt) {}

    public record Interest(String brand, String category, long views) {}

    public record Settings(
            List<Stored> preferences, List<Interest> interests, List<String> brands, List<String> categories) {}

    public record Recommendation(String brand, String category, Screen screen, BigDecimal maxPrice, boolean forOther) {
        public static final Recommendation ANY = new Recommendation(null, null, null, null, false);
    }
}
