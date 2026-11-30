package com.serviceflow.controller;

import com.serviceflow.model.PreferenceModels;
import com.serviceflow.security.CurrentPrincipal;
import com.serviceflow.service.CustomerPreferences;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/me/preferences")
public final class CustomerPreferencesController {
    private final CustomerPreferences preferences;

    public CustomerPreferencesController(CustomerPreferences preferences) {
        this.preferences = preferences;
    }

    @GetMapping
    PreferenceModels.Settings get(Authentication authentication) {
        return preferences.settings(CurrentPrincipal.from(authentication).requireCustomerId());
    }

    @PutMapping("/{kind}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void set(Authentication authentication, @PathVariable PreferenceModels.Kind kind, @Valid @RequestBody Value value) {
        preferences.set(
                CurrentPrincipal.from(authentication).requireCustomerId(),
                new PreferenceModels.Edit(kind, value.value()));
    }

    @DeleteMapping("/{kind}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(Authentication authentication, @PathVariable PreferenceModels.Kind kind) {
        preferences.set(
                CurrentPrincipal.from(authentication).requireCustomerId(), new PreferenceModels.Edit(kind, null));
    }

    @PostMapping("/views/{productId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void view(Authentication authentication, @PathVariable long productId) {
        preferences.recordView(CurrentPrincipal.from(authentication).requireCustomerId(), productId);
    }

    @DeleteMapping("/views")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void clearViews(Authentication authentication) {
        preferences.clearViews(CurrentPrincipal.from(authentication).requireCustomerId());
    }

    public record Value(@NotBlank @Size(max = 120) String value) {}
}
