package com.tariffhelper.llm;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Claude (or another model) through OpenRouter's {@code /v1/chat/completions} endpoint, including reading a payslip
 * file.
 *
 * A file is only ever sent for a Claude model, and the request tells OpenRouter to use Anthropic and nothing else, with
 * no fallback to another host, only an endpoint that does not collect data, and the model's own PDF reading rather than
 * a separate parsing service.
 *
 * Privacy: prompts, files and model answers are never logged. Only status codes, token counts and cost are.
 */
public class OpenRouterChatApi implements ChatApi {

    private static final Logger log = LoggerFactory.getLogger(OpenRouterChatApi.class);

    /**
     * Claude Sonnet 5.5 thinks before answering and the thinking counts against the token limit, so a small limit
     * (the agreement suggestion asks for 200) could leave an empty answer. Only tokens actually used are paid for.
     */
    static final int MIN_TEXT_TOKENS = 4000;

    private final RestClient restClient;
    private final OpenRouterProperties props;

    public OpenRouterChatApi(RestClient restClient, OpenRouterProperties props) {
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

    @Override
    public String send(String system, String user, int maxTokens) {
        return post(payload(system, user, Math.max(maxTokens, MIN_TEXT_TOKENS), "low"), false);
    }

    /** Only Claude models: the privacy page promises the payslip goes to Claude from Anthropic. */
    @Override
    public boolean supportsFiles() {
        return props.model().startsWith("anthropic/");
    }

    @Override
    public String sendFile(String system, String user, String mediaType, byte[] file, int maxTokens) {
        if (!supportsFiles()) {
            throw new LlmException("This AI provider cannot read files");
        }
        boolean pdf = "application/pdf".equals(mediaType);
        String data = "data:" + mediaType + ";base64," + Base64.getEncoder().encodeToString(file);
        Map<String, Object> attachment = pdf
                ? Map.of("type", "file", "file", Map.of("filename", "payslip.pdf", "file_data", data))
                : Map.of("type", "image_url", "image_url", Map.of("url", data));
        Map<String, Object> payload = payload(system,
                List.of(Map.of("type", "text", "text", user), attachment), maxTokens, "medium");
        payload.put("provider", Map.of(
                "only", List.of("anthropic"),
                "allow_fallbacks", false,
                "data_collection", "deny"));
        if (pdf) {
            payload.put("plugins", List.of(Map.of("id", "file-parser", "pdf", Map.of("engine", "native"))));
        }
        return post(payload, true);
    }

    /** @param user a String (plain text) or a list of content parts */
    private Map<String, Object> payload(String system, Object user, int maxTokens, String effort) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", props.model());
        payload.put("max_tokens", maxTokens);
        payload.put("reasoning", Map.of("effort", effort));
        payload.put("messages", List.of(
                Map.of("role", "system", "content", system),
                Map.of("role", "user", "content", user)));
        return payload;
    }

    private String post(Map<String, Object> payload, boolean payslip) {
        JsonNode response;
        try {
            response = restClient.post()
                    .uri("/v1/chat/completions")
                    .header("Authorization", "Bearer " + props.apiKey())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RestClientResponseException e) {
            int status = e.getStatusCode().value();
            log.error("OpenRouter API returned an error: status={}", status);
            throw new LlmException("The AI service returned an error (HTTP " + status + ")");
        } catch (RestClientException e) {
            log.error("OpenRouter API call failed: {}", e.getClass().getSimpleName());
            throw new LlmException("Could not reach the AI service");
        }

        if (response == null) {
            throw new LlmException("The AI service returned an empty response");
        }

        // An error can also arrive with HTTP 200. Only its numeric code is logged: the message may quote the request.
        JsonNode choice = response.path("choices").path(0);
        JsonNode error = response.hasNonNull("error") ? response.get("error") : choice.get("error");
        if (error != null && !error.isNull()) {
            int code = error.path("code").asInt(-1);
            log.error("OpenRouter API returned an error: code={}", code);
            throw new LlmException("The AI service returned an error (code " + code + ")");
        }

        JsonNode usage = response.path("usage");
        int inputTokens = usage.path("prompt_tokens").asInt(-1);
        int outputTokens = usage.path("completion_tokens").asInt(-1);
        log.info("OpenRouter usage: inputTokens={}, outputTokens={}, finishReason={}", inputTokens, outputTokens,
                choice.path("finish_reason").asText("unknown"));
        if (payslip) {
            // Tokens and money only, never anything from the payslip. The cost is the one OpenRouter reports.
            JsonNode cost = usage.path("cost");
            log.info("Payslip reading cost: model={}, inputTokens={}, outputTokens={}, total cost to read payslip = {} USD",
                    props.model(), inputTokens, outputTokens,
                    cost.isNumber() ? cost.decimalValue().toPlainString() : "unknown");
        }

        return choice.path("message").path("content").asText("");
    }
}
