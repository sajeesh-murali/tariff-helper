package com.tariffhelper.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The AI's suggestion and the final choice are kept, as ids only, when an estimate succeeds. */
@SpringBootTest(properties = "app.rate-limit.per-client-per-minute=1000")
@AutoConfigureMockMvc
class SuggestionFeedbackIntegrationTest {

    private static final Path FILE;

    static {
        try {
            FILE = Files.createTempDirectory("feedback").resolve("feedback.jsonl");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void feedbackFile(DynamicPropertyRegistry registry) {
        registry.add("app.feedback.file", FILE::toString);
    }

    @Autowired
    MockMvc mvc;

    private org.springframework.test.web.servlet.ResultActions estimate(String extra) throws Exception {
        return mvc.perform(post("/api/estimates").contentType(MediaType.APPLICATION_JSON)
                .content("{\"agreementId\":\"ks-hta\",\"jobCategory\":\"KS-05\",\"positionPercent\":100,"
                        + "\"currentAnnualSalary\":500000,\"experiences\":[]" + extra + "}"));
    }

    @Test
    void theSuggestionAndTheCorrectionAreKeptTogether() throws Exception {
        Files.deleteIfExists(FILE);

        estimate(",\"suggestedAgreementId\":\"ks-hta\",\"suggestedJobCategory\":\"KS-02\"").andExpect(status().isOk());

        List<String> lines = Files.readAllLines(FILE);
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0)).contains("\"aiAgreementId\":\"ks-hta\"").contains("\"aiLonnsgruppeId\":\"KS-02\"")
                .contains("\"chosenAgreementId\":\"ks-hta\"").contains("\"chosenLonnsgruppeId\":\"KS-05\"")
                .doesNotContain("500000");
    }

    @Test
    void nothingIsKeptWithoutASuggestionOrWhenTheEstimateFails() throws Exception {
        Files.deleteIfExists(FILE);

        estimate("").andExpect(status().isOk());
        mvc.perform(post("/api/estimates").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agreementId\":\"ks-hta\",\"jobCategory\":\"NOPE\",\"experiences\":[],"
                                + "\"suggestedJobCategory\":\"KS-02\"}"))
                .andExpect(status().isBadRequest());

        assertThat(FILE).doesNotExist();
    }

    @Test
    void aSuggestionThatIsNotAnIdIsRefused() throws Exception {
        estimate(",\"suggestedJobCategory\":\"KS-02\n{evil}\"").andExpect(status().isBadRequest());
    }
}
