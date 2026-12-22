package com.litetask.ai.config;

import com.litetask.common.ai.ModelCapability;
import com.litetask.common.ai.ModelProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Resolves the safe, displayable model metadata used by logs, health and debug APIs. */
@Component
@RequiredArgsConstructor
public class ModelCapabilityResolver {

    private final ModelProperties modelProperties;
    private final AiProviderProperties providerProperties;

    /**
     * Builds the {@link ModelCapability} describing the currently active provider model,
     * combining model metadata from {@link ModelProperties} with capability flags derived
     * from the active {@link ModelProfile}. Used by logs, health and debug APIs; never
     * includes secrets.
     *
     * @return the resolved displayable capability metadata for the active model profile
     */
    public ModelCapability current() {
        ModelProfile profile = ModelProfile.fromConfig(providerProperties.getActiveProfile());
        return new ModelCapability(
                modelProperties.getProvider(),
                modelProperties.getBaseUrl(),
                modelProperties.getChatModel(),
                modelProperties.getContextWindow(),
                modelProperties.getMaxOutputTokens(),
                modelProperties.getTimeout(),
                profile.supportsStream(),
                profile.supportsJsonMode(),
                profile.name().toLowerCase().replace('_', '-')
        );
    }
}
