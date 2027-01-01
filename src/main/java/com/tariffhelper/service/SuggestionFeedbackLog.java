package com.tariffhelper.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Keeps the AI's suggestion and the person's final choice of tariffavtale and lønnsgruppe, one JSON line per estimate,
 * so the accuracy of the suggestions can be followed over time (requirement from the business, owner decision).
 *
 * A line holds the time, four register or agreement ids and nothing else: no payslip, no name, no employer, no salary,
 * no work history and nothing that links two lines to one person. Writing is switched off when
 * {@code app.feedback.file} is empty, and a write that fails never fails the estimate.
 */
@Component
public class SuggestionFeedbackLog {

    private static final Logger log = LoggerFactory.getLogger(SuggestionFeedbackLog.class);

    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper();

    public SuggestionFeedbackLog(@Value("${app.feedback.file:}") String file) {
        this.file = file == null || file.isBlank() ? null : Path.of(file);
    }

    public boolean enabled() {
        return file != null;
    }

    /** Only called when the person's form carried an AI suggestion; a null id means the AI gave none. */
    public synchronized void record(String suggestedAgreementId, String chosenAgreementId,
                                    String suggestedLonnsgruppe, String chosenLonnsgruppe) {
        if (file == null) {
            return;
        }
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("time", Instant.now().toString());
        line.put("aiAgreementId", suggestedAgreementId);
        line.put("chosenAgreementId", chosenAgreementId);
        line.put("aiLonnsgruppeId", suggestedLonnsgruppe);
        line.put("chosenLonnsgruppeId", chosenLonnsgruppe);
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, mapper.writeValueAsString(line) + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("Could not write the suggestion feedback ({})", e.getClass().getSimpleName());
        }
    }
}
