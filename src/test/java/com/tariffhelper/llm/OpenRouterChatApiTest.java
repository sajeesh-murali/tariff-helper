package com.tariffhelper.llm;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class OpenRouterChatApiTest {

    private static final String URL = "https://openrouter.test/api/v1/chat/completions";
    private static final String ANSWER = "{\"choices\":[{\"message\":{\"content\":\"{}\"},\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":3000,\"completion_tokens\":400,\"cost\":0.0100}}";

    private final RestClient.Builder builder = RestClient.builder().baseUrl("https://openrouter.test/api");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final OpenRouterChatApi api = api("anthropic/claude-sonnet-5.5");

    private OpenRouterChatApi api(String model) {
        return new OpenRouterChatApi(builder.build(),
                new OpenRouterProperties("test-key", model, "https://openrouter.test/api", 1500, 120));
    }

    @Test
    void aPictureIsSentAsADataUrlAndOnlyToAnthropic() {
        byte[] picture = {1, 2, 3};
        server.expect(requestTo(URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer test-key"))
                .andExpect(jsonPath("$.model").value("anthropic/claude-sonnet-5.5"))
                .andExpect(jsonPath("$.max_tokens").value(16000))
                .andExpect(jsonPath("$.reasoning.effort").value("medium"))
                .andExpect(jsonPath("$.messages[0].content").value("SYSTEM"))
                .andExpect(jsonPath("$.messages[1].content[0].text").value("USER"))
                .andExpect(jsonPath("$.messages[1].content[1].type").value("image_url"))
                .andExpect(jsonPath("$.messages[1].content[1].image_url.url")
                        .value("data:image/jpeg;base64," + Base64.getEncoder().encodeToString(picture)))
                .andExpect(jsonPath("$.provider.only[0]").value("anthropic"))
                .andExpect(jsonPath("$.provider.only.length()").value(1))
                .andExpect(jsonPath("$.provider.allow_fallbacks").value(false))
                .andExpect(jsonPath("$.provider.data_collection").value("deny"))
                .andExpect(jsonPath("$.plugins").doesNotExist())
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        assertThat(api.sendFile("SYSTEM", "USER", "image/jpeg", picture, 16000)).isEqualTo("{}");
        server.verify();
    }

    @Test
    void aPdfIsSentAsAFileAndReadByTheModelItself() {
        byte[] pdf = "%PDF-1.4 invented".getBytes();
        server.expect(requestTo(URL))
                .andExpect(jsonPath("$.messages[1].content[1].type").value("file"))
                .andExpect(jsonPath("$.messages[1].content[1].file.filename").value("payslip.pdf"))
                .andExpect(jsonPath("$.messages[1].content[1].file.file_data")
                        .value("data:application/pdf;base64," + Base64.getEncoder().encodeToString(pdf)))
                .andExpect(jsonPath("$.plugins[0].id").value("file-parser"))
                .andExpect(jsonPath("$.plugins[0].pdf.engine").value("native"))
                .andExpect(jsonPath("$.provider.only[0]").value("anthropic"))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        api.sendFile("S", "U", "application/pdf", pdf, 16000);
        server.verify();
    }

    @Test
    void aTextCallLeavesRoomForThinking() {
        server.expect(requestTo(URL))
                .andExpect(jsonPath("$.max_tokens").value(OpenRouterChatApi.MIN_TEXT_TOKENS))
                .andExpect(jsonPath("$.reasoning.effort").value("low"))
                .andExpect(jsonPath("$.messages[1].content").value("USER"))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        assertThat(api.send("SYSTEM", "USER", 200)).isEqualTo("{}");
        server.verify();
    }

    @Test
    void anErrorStatusBecomesAnLlmExceptionWithoutTheResponseBody() {
        server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                .body("{\"error\":{\"message\":\"SECRET\"}}").contentType(MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> api.sendFile("S", "U", "image/png", new byte[] {1}, 16000))
                .isInstanceOf(LlmException.class)
                .hasMessage("The AI service returned an error (HTTP 401)");
    }

    @Test
    void anErrorSentWithStatus200IsAlsoAFailure() {
        server.expect(requestTo(URL)).andRespond(withSuccess(
                "{\"error\":{\"code\":402,\"message\":\"SECRET\"}}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> api.send("S", "U", 200))
                .isInstanceOf(LlmException.class)
                .hasMessage("The AI service returned an error (code 402)");
    }

    @Test
    void thePayslipCallLogsWhatItCostAndNothingFromThePayslip() {
        Logger logger = (Logger) LoggerFactory.getLogger(OpenRouterChatApi.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            server.expect(requestTo(URL)).andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

            api.sendFile("S", "U", "application/pdf", "%PDF-1.4 SECRET-NAME".getBytes(), 16000);

            var messages = logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(messages).anyMatch(m -> m.contains("total cost to read payslip = 0.01")
                    && m.contains("inputTokens=3000") && m.contains("outputTokens=400"));
            assertThat(String.join(" | ", messages)).doesNotContain("SECRET-NAME")
                    .doesNotContain(Base64.getEncoder().encodeToString("%PDF-1.4 SECRET-NAME".getBytes()));
        } finally {
            logger.detachAppender(logs);
        }
    }

    @Test
    void onlyAClaudeModelIsEverSentAFile() {
        assertThat(api.supportsFiles()).isTrue();
        OpenRouterChatApi llama = api("meta-llama/llama-3.1-8b-instruct");
        assertThat(llama.supportsFiles()).isFalse();
        assertThatThrownBy(() -> llama.sendFile("S", "U", "image/png", new byte[] {1}, 100))
                .isInstanceOf(LlmException.class);
        server.verify(); // nothing was sent
    }
}
