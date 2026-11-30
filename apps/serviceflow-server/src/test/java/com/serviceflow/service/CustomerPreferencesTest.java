package com.serviceflow.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.serviceflow.mapper.CustomerPreferenceMapper;
import com.serviceflow.model.PreferenceModels;
import com.serviceflow.model.PreferenceModels.Kind;
import com.serviceflow.model.PreferenceModels.Recommendation;
import com.serviceflow.model.PreferenceModels.Screen;
import com.serviceflow.model.ProductModels;
import com.serviceflow.model.ProductModels.ProductView;
import com.serviceflow.security.CurrentPrincipal;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CustomerPreferencesTest {
    private final CustomerPreferenceMapper mapper = mock(CustomerPreferenceMapper.class);
    private final ProductService products = mock(ProductService.class);
    private final CustomerPreferences preferences = new CustomerPreferences(mapper, products);
    private final CurrentPrincipal owner = new CurrentPrincipal("owner", "CUSTOMER", 7L);
    private final ProductView huawei = product(1, "HUAWEI", "6.8英寸", 2999);
    private final ProductView apple = product(2, "Apple", "6.1英寸", 4999);

    @BeforeEach
    void catalogue() {
        when(products.search(isNull(), eq("phone"), eq(0), eq(50)))
                .thenReturn(new ProductModels.ProductPage(List.of(huawei, apple), 0, 50, 2));
    }

    @Test
    void explicitPreferenceRanksAheadOfBrowsedBrandAndOnlyDuringRecommendation() {
        when(mapper.preferences(7L))
                .thenReturn(List.of(new PreferenceModels.Stored(Kind.BRAND, "Apple", "message:0", Instant.EPOCH)));
        when(mapper.recentInterests(eq(7L), any()))
                .thenReturn(List.of(new PreferenceModels.Interest("HUAWEI", "phone", 12)));
        assertThat(preferences.recommend(owner, new Recommendation(null, "phone", null, null, false)))
                .containsExactly(apple, huawei);
        assertThat(preferences.recommend(owner, new Recommendation("HUAWEI", "phone", null, null, false)))
                .containsExactly(huawei);
    }

    @Test
    void recommendationForSomeoneElseDoesNotReadTheAccountsPreferencesOrVisits() {
        assertThat(preferences.recommend(owner, new Recommendation(null, "phone", Screen.LARGE, null, true)))
                .containsExactly(huawei, apple);
        verifyNoInteractions(mapper);
    }

    @Test
    void currentBudgetExcludesSavedBrandWhenItsPriceExceedsTheLimit() {
        when(mapper.preferences(7L))
                .thenReturn(List.of(new PreferenceModels.Stored(Kind.BRAND, "Apple", "message:0", Instant.EPOCH)));
        var request = new Recommendation(null, "phone", null, BigDecimal.valueOf(3500), false);
        assertThat(preferences.recommend(owner, request)).containsExactly(huawei);
    }

    private ProductView product(long id, String brand, String size, int price) {
        return new ProductView(
                id,
                "SKU-" + id,
                brand + " phone",
                brand,
                "Model",
                "phone",
                Map.of("screen_size", size),
                BigDecimal.valueOf(price),
                "ON_SALE");
    }
}
