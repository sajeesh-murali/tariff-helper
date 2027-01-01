package com.tariffhelper.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SuggestionFeedbackLogTest {

    @TempDir
    Path dir;

    @Test
    void writesOneLineWithTheSuggestionAndTheFinalChoiceAndNothingElse() throws Exception {
        Path file = dir.resolve("sub/feedback.jsonl");
        SuggestionFeedbackLog log = new SuggestionFeedbackLog(file.toString());

        log.record("ks-hta", "ks-hta", "KS-02", "KS-05");
        log.record("pbl", "virke-barnehager", null, "VB-05");

        List<String> lines = Files.readAllLines(file);
        assertThat(lines).hasSize(2);
        JsonNode first = new ObjectMapper().readTree(lines.get(0));
        assertThat(first.fieldNames()).toIterable()
                .containsExactly("time", "aiAgreementId", "chosenAgreementId", "aiLonnsgruppeId", "chosenLonnsgruppeId");
        assertThat(first.get("aiLonnsgruppeId").asText()).isEqualTo("KS-02");
        assertThat(first.get("chosenLonnsgruppeId").asText()).isEqualTo("KS-05");
        JsonNode second = new ObjectMapper().readTree(lines.get(1));
        assertThat(second.get("aiLonnsgruppeId").isNull()).isTrue();
        assertThat(second.get("chosenAgreementId").asText()).isEqualTo("virke-barnehager");
    }

    @Test
    void writesNothingWhenNoFileIsConfigured() {
        SuggestionFeedbackLog log = new SuggestionFeedbackLog("");

        assertThat(log.enabled()).isFalse();
        log.record("ks-hta", "ks-hta", "KS-02", "KS-05");
    }

    @Test
    void aFailingWriteNeverThrows() throws Exception {
        // the "file" is a directory, so it cannot be written
        SuggestionFeedbackLog log = new SuggestionFeedbackLog(Files.createDirectory(dir.resolve("d")).toString());

        log.record("ks-hta", "ks-hta", "KS-02", "KS-05");
    }
}
