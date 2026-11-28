package com.tariffhelper.llm;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.math.BigDecimal;

/**
 * Settings for the Claude client, bound from {@code app.llm.claude.*} in application.yml. The two prices are only used
 * to log what a call cost; set them to the current price of the chosen model.
 */
@ConfigurationProperties(prefix = "app.llm.claude")
public record ClaudeProperties(
        String apiKey,
        @DefaultValue("claude-sonnet-5-5") String model,
        @DefaultValue("https://api.anthropic.com") String baseUrl,
        @DefaultValue("1500") int maxTokens,
        @DefaultValue("120") int timeoutSeconds,
        @DefaultValue("2.00") BigDecimal inputUsdPerMillionTokens,
        @DefaultValue("10.00") BigDecimal outputUsdPerMillionTokens) {
}
