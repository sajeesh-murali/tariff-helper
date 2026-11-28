package com.tariffhelper.llm;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One call to the Anthropic Messages API, shared by every Claude-backed client.
 *
 * Privacy: prompts and model answers are never logged. Only status codes and token counts are.
 */
public class ClaudeMessagesApi implements ChatApi {

    private static final Logger log = LoggerFactory.getLogger(ClaudeMessagesApi.class);

    private static final String API_VERSION = "2023-06-01";

    private final RestClient restClient;
    private final ClaudeProperties props;

    public ClaudeMessagesApi(RestClient restClient, ClaudeProperties props) {
        this.restClient = restClient;
        this.props = props;
    }

    @Override
    public String model() {
        return props.model();
    }

    @Override
    public int maxTokens() {
        return props.maxTokens();
    }

    /** Sends one user message and returns the joined text blocks of the answer (may be empty). */
    @Override
    public String send(String system, String user, int maxTokens) {
        return post(system, user, maxTokens, null, false);
    }

    @Override
    public boolean supportsFiles() {
        return true;
    }

    /**
     * Sends the file as a base64 "document" block (PDF) or "image" block (picture) before the text, as the Messages API
     * expects. Effort is medium: the model reads a form, it does not need to think long. The file is never logged.
     */
    @Override
    public String sendFile(String system, String user, String mediaType, byte[] file, int maxTokens) {
        boolean pdf = "application/pdf".equals(mediaType);
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("type", "base64");
        source.put("media_type", mediaType);
        source.put("data", java.util.Base64.getEncoder().encodeToString(file));
        List<Map<String, Object>> content = List.of(
                Map.of("type", pdf ? "document" : "image", "source", source),
                Map.of("type", "text", "text", user));
        return post(system, content, maxTokens, Map.of("effort", "medium"), true);
    }

    /**
     * What a call cost in US dollars at the configured prices, to 4 decimals, or "unknown" when the answer carried no
     * token counts. Prompt-cache tokens are not priced separately; the payslip call does not use the cache.
     */
    String costUsd(int inputTokens, int outputTokens) {
        if (inputTokens < 0 || outputTokens < 0) {
            return "unknown";
        }
        BigDecimal million = BigDecimal.valueOf(1_000_000);
        BigDecimal cost = props.inputUsdPerMillionTokens().multiply(BigDecimal.valueOf(inputTokens))
                .add(props.outputUsdPerMillionTokens().multiply(BigDecimal.valueOf(outputTokens)))
                .divide(million, 4, RoundingMode.HALF_UP);
        return cost.toPlainString();
    }

    /** @param user a String (plain text) or a list of content blocks */
    private String post(String system, Object user, int maxTokens, Map<String, Object> outputConfig,
                        boolean payslip) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", props.model());
        payload.put("max_tokens", maxTokens);
        payload.put("system", system);
        if (outputConfig != null) {
            payload.put("output_config", outputConfig);
        }
        payload.put("messages", List.of(Map.of("role", "user", "content", user)));

        JsonNode response;
        try {
            response = restClient.post()
                    .uri("/v1/messages")
                    .header("x-api-key", props.apiKey())
                    .header("anthropic-version", API_VERSION)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RestClientResponseException e) {
            int status = e.getStatusCode().value();
            log.error("Claude API returned an error: status={}", status);
            throw new LlmException("The AI service returned an error (HTTP " + status + ")");
        } catch (RestClientException e) {
            log.error("Claude API call failed: {}", e.getClass().getSimpleName());
            throw new LlmException("Could not reach the AI service");
        }

        if (response == null) {
            throw new LlmException("The AI service returned an empty response");
        }

        JsonNode usage = response.path("usage");
        int inputTokens = usage.path("input_tokens").asInt(-1);
        int outputTokens = usage.path("output_tokens").asInt(-1);
        log.info("Claude usage: inputTokens={}, outputTokens={}, stopReason={}", inputTokens, outputTokens,
                response.path("stop_reason").asText("unknown"));
        if (payslip) {
            // Tokens and money only, never anything from the payslip. Output tokens include the model's thinking.
            log.info("Payslip reading cost: model={}, inputTokens={}, outputTokens={}, total cost to read payslip = {} USD",
                    props.model(), inputTokens, outputTokens, costUsd(inputTokens, outputTokens));
        }

        StringBuilder text = new StringBuilder();
        for (JsonNode block : response.path("content")) {
            if ("text".equals(block.path("type").asText())) {
                text.append(block.path("text").asText());
            }
        }
        return text.toString();
    }
}
