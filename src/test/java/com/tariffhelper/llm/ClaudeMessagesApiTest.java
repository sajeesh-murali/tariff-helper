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
            new ClaudeProperties("test-key", "claude-sonnet-5-5", "https://api.anthropic.test", 1500, 120));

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
