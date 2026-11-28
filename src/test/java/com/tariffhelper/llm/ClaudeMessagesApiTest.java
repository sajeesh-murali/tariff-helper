package com.tariffhelper.llm;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** No real model is called: the HTTP request is checked and answered by {@link MockRestServiceServer}. */
class ClaudeMessagesApiTest {

    private static final String ANSWER = "{\"content\":[{\"type\":\"text\",\"text\":\"{\\\"lonnstrinn\\\":31}\"}],"
            + "\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}";

    private final RestClient.Builder builder = RestClient.builder().baseUrl("https://api.anthropic.test");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final ClaudeMessagesApi api = new ClaudeMessagesApi(builder.build(),
            new ClaudeProperties("test-key", "claude-sonnet-5-5", "https://api.anthropic.test", 1500, 120, new java.math.BigDecimal("2.00"), new java.math.BigDecimal("10.00")));

    @Test
    void aPdfIsSentAsABase64DocumentBlockBeforeTheText() {
        byte[] pdf = "%PDF-1.4 invented".getBytes(StandardCharsets.US_ASCII);
        server.expect(requestTo("https://api.anthropic.test/v1/messages"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-api-key", "test-key"))
                .andExpect(header("anthropic-version", "2023-06-01"))
                .andExpect(jsonPath("$.model").value("claude-sonnet-5-5"))
                .andExpect(jsonPath("$.max_tokens").value(4000))
                .andExpect(jsonPath("$.system").value("SYSTEM"))
                .andExpect(jsonPath("$.output_config.effort").value("medium"))
                .andExpect(jsonPath("$.messages[0].role").value("user"))
                .andExpect(jsonPath("$.messages[0].content[0].type").value("document"))
                .andExpect(jsonPath("$.messages[0].content[0].source.type").value("base64"))
                .andExpect(jsonPath("$.messages[0].content[0].source.media_type").value("application/pdf"))
                .andExpect(jsonPath("$.messages[0].content[0].source.data")
                        .value(Base64.getEncoder().encodeToString(pdf)))
                .andExpect(jsonPath("$.messages[0].content[1].type").value("text"))
                .andExpect(jsonPath("$.messages[0].content[1].text").value("USER"))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        String answer = api.sendFile("SYSTEM", "USER", "application/pdf", pdf, 4000);

        assertThat(answer).isEqualTo("{\"lonnstrinn\":31}");
        server.verify();
    }

    @Test
    void aPictureIsSentAsAnImageBlock() {
        server.expect(requestTo("https://api.anthropic.test/v1/messages"))
                .andExpect(jsonPath("$.messages[0].content[0].type").value("image"))
                .andExpect(jsonPath("$.messages[0].content[0].source.media_type").value("image/jpeg"))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        api.sendFile("S", "U", "image/jpeg", new byte[] {1, 2, 3}, 4000);

        server.verify();
    }

    @Test
    void aPlainTextCallStillSendsAStringAndNoEffort() {
        server.expect(requestTo("https://api.anthropic.test/v1/messages"))
                .andExpect(jsonPath("$.messages[0].content").value("hello"))
                .andExpect(jsonPath("$.output_config").doesNotExist())
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        api.send("S", "hello", 400);

        server.verify();
    }

    @Test
    void anErrorStatusBecomesAGenericLlmExceptionWithoutThePayload() {
        server.expect(requestTo("https://api.anthropic.test/v1/messages")).andRespond(withServerError());

        assertThatThrownBy(() -> api.sendFile("S", "U", "application/pdf", "%PDF-1.4 secret".getBytes(), 100))
                .isInstanceOf(LlmException.class)
                .hasMessage("The AI service returned an error (HTTP 500)");
    }

    @Test
    void thePayslipCallLogsWhatItCostAndNothingFromThePayslip() {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ClaudeMessagesApi.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs =
                new ch.qos.logback.core.read.ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            // 12 000 tokens in and 800 out at $2 / $10 per million: 0.024 + 0.008 = $0.0320
            server.expect(requestTo("https://api.anthropic.test/v1/messages")).andRespond(withSuccess(
                    "{\"content\":[{\"type\":\"text\",\"text\":\"{}\"}],\"stop_reason\":\"end_turn\","
                            + "\"usage\":{\"input_tokens\":12000,\"output_tokens\":800}}", MediaType.APPLICATION_JSON));

            api.sendFile("S", "U", "application/pdf", "%PDF-1.4 SECRET-NAME".getBytes(), 4000);

            java.util.List<String> messages = logs.list.stream().map(e -> e.getFormattedMessage()).toList();
            assertThat(messages).anyMatch(m -> m.contains("total cost to read payslip = 0.0320 USD")
                    && m.contains("inputTokens=12000") && m.contains("outputTokens=800")
                    && m.contains("claude-sonnet-5-5"));
            assertThat(String.join(" | ", messages)).doesNotContain("SECRET-NAME");
        } finally {
            logger.detachAppender(logs);
        }
    }

    @Test
    void aTextCallDoesNotLogAPayslipCostAndTheCostFollowsTheConfiguredPrices() {
        assertThat(api.costUsd(12000, 800)).isEqualTo("0.0320");
        assertThat(api.costUsd(0, 0)).isEqualTo("0.0000");
        assertThat(api.costUsd(-1, 5)).isEqualTo("unknown");
        ClaudeMessagesApi haiku = new ClaudeMessagesApi(builder.build(), new ClaudeProperties("k", "claude-haiku-5-5",
                "https://api.anthropic.test", 1500, 120, new java.math.BigDecimal("0.10"), new java.math.BigDecimal("0.50")));
        assertThat(haiku.costUsd(1_000_000, 1_000_000)).isEqualTo("0.6000");
    }

    @Test
    void onlyTheClaudeApiReadsFiles() {
        assertThat(api.supportsFiles()).isTrue();
        ChatApi other = new ChatApi() {
            public String model() { return "x"; }
            public int maxTokens() { return 1; }
            public String send(String system, String user, int maxTokens) { return ""; }
        };
        assertThat(other.supportsFiles()).isFalse();
        assertThatThrownBy(() -> other.sendFile("S", "U", "application/pdf", new byte[1], 1))
                .isInstanceOf(LlmException.class);
    }
}
