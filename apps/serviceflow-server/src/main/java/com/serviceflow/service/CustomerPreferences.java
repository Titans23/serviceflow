package com.serviceflow.service;

import com.serviceflow.mapper.CustomerPreferenceMapper;
import com.serviceflow.model.PreferenceModels;
import com.serviceflow.model.PreferenceModels.Edit;
import com.serviceflow.model.PreferenceModels.Kind;
import com.serviceflow.model.PreferenceModels.Recommendation;
import com.serviceflow.model.PreferenceModels.Screen;
import com.serviceflow.model.ProductModels.ProductView;
import com.serviceflow.security.CurrentPrincipal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class CustomerPreferences {
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final Pattern INCHES = Pattern.compile("\\d+(?:\\.\\d+)?");
    private final CustomerPreferenceMapper mapper;
    private final ProductService products;

    public CustomerPreferences(CustomerPreferenceMapper mapper, ProductService products) {
        this.mapper = mapper;
        this.products = products;
    }

    public PreferenceModels.Settings settings(long customerId) {
        return new PreferenceModels.Settings(
                mapper.preferences(customerId), interests(customerId), mapper.brands(), mapper.categories());
    }

    public Edit normalize(Edit edit) {
        if (edit.value() == null) return edit;
        String value = edit.value().strip();
        List<String> options =
                switch (edit.kind()) {
                    case BRAND -> mapper.brands();
                    case CATEGORY -> mapper.categories();
                    case SCREEN -> List.of(Screen.SMALL.name(), Screen.LARGE.name());
                };
        String canonical = options.stream()
                .filter(option -> option.equalsIgnoreCase(value))
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "该偏好值不在可选范围内"));
        return new Edit(edit.kind(), canonical);
    }

    public void set(long customerId, Edit edit) {
        apply(customerId, normalize(edit), null);
    }

    public void saveFromChat(long sessionId, String requestId, List<Edit> edits) {
        if (edits.isEmpty()) return;
        var source = mapper.chatSource(sessionId, requestId);
        if (source == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
        for (Edit edit : edits) apply(source.customerId(), edit, source.userMessageId() + ":0");
    }

    private void apply(long customerId, Edit edit, String sourceEventId) {
        if (edit.value() == null) mapper.delete(customerId, edit.kind());
        else mapper.save(customerId, edit.kind(), edit.value(), sourceEventId);
    }

    public void recordView(long customerId, long productId) {
        mapper.recordView(customerId, productId, LocalDate.now(BEIJING));
    }

    public void clearViews(long customerId) {
        mapper.deleteViews(customerId);
    }

    private List<PreferenceModels.Interest> interests(long customerId) {
        return mapper.recentInterests(customerId, LocalDate.now(BEIJING).minusDays(29));
    }

    public List<ProductView> recommend(CurrentPrincipal principal, Recommendation request) {
        List<ProductView> available = products.search(null, request.category(), 0, 50).items().stream()
                .filter(product -> "ON_SALE".equals(product.saleStatus()))
                .filter(product -> request.brand() == null || same(request.brand(), product.brand()))
                .filter(product -> request.maxPrice() == null
                        || (product.listPrice() != null && product.listPrice().compareTo(request.maxPrice()) <= 0))
                .toList();
        var profile = available.isEmpty() || !"CUSTOMER".equals(principal.role()) || request.forOther()
                ? Profile.EMPTY
                : profile(principal.requireCustomerId());
        String screen = profile.values().get(Kind.SCREEN);
        Screen remembered = screen == null || request.screen() != null ? null : Screen.valueOf(screen);
        // 本轮限制优先。显式偏好决定排序，近期浏览次数只用于区分其他条件相近的结果。
        return available.stream()
                .sorted(Comparator.<ProductView>comparingDouble(product -> screenRank(product, request.screen()))
                        .thenComparingInt(product -> -matches(product, profile.values()))
                        .thenComparingDouble(product -> screenRank(product, remembered))
                        .thenComparingLong(product -> -profile.interests().stream()
                                .filter(interest -> same(interest.brand(), product.brand())
                                        && same(interest.category(), product.category()))
                                .mapToLong(PreferenceModels.Interest::views)
                                .sum())
                        .thenComparingLong(ProductView::id))
                .limit(3)
                .toList();
    }

    private Profile profile(long customerId) {
        try {
            var values = new EnumMap<Kind, String>(Kind.class);
            mapper.preferences(customerId).forEach(item -> values.put(item.kind(), item.value()));
            return new Profile(values, interests(customerId));
        } catch (DataAccessException unavailable) {
            return Profile.EMPTY;
        }
    }

    private static int matches(ProductView product, Map<Kind, String> preferences) {
        return (same(preferences.get(Kind.BRAND), product.brand()) ? 1 : 0)
                + (same(preferences.get(Kind.CATEGORY), product.category()) ? 1 : 0);
    }

    private static boolean same(String left, String right) {
        return left != null && left.equalsIgnoreCase(right);
    }

    private static double screenRank(ProductView product, Screen screen) {
        if (screen == null) return 0;
        var inches = INCHES.matcher(Objects.toString(product.specs().get("screen_size"), ""));
        if (!inches.find()) return Double.POSITIVE_INFINITY;
        double size = Double.parseDouble(inches.group());
        return screen == Screen.SMALL ? size : -size;
    }

    private record Profile(Map<Kind, String> values, List<PreferenceModels.Interest> interests) {
        private static final Profile EMPTY = new Profile(Map.of(), List.of());
    }
}
