package com.tariffhelper.llm;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tariffhelper.api.dto.request.ExperienceDto;
import com.tariffhelper.domain.JobCategory;
import com.tariffhelper.domain.PerExperience;
import com.tariffhelper.domain.SeniorityResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.YearMonth;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Asks the model how many months of each period count towards seniority under the agreement's rules (column O of the
 * tariff register). Owner decision: the model decides the months; the code only checks them. A period can never get
 * more months than were entered for it, a calendar month never counts twice over all periods, and the note is plain
 * text. Anything else rejects the whole answer and the caller falls back to the code's calculation. The pay step is
 * still looked up in code from the months. This never throws.
 *
 * Privacy: the work history sent has kinds, country, relevance, work type and dates, no employer names. The prompt and
 * the answer are never logged, only which check failed.
 */
public class ChatSeniorityAdvisor implements SeniorityAdvisor {

    private static final Logger log = LoggerFactory.getLogger(ChatSeniorityAdvisor.class);

    static final int MAX_TOKENS = 8000;
    static final int MAX_NOTE_CHARS = 200;
    static final String DEFAULT_NOTE = "Vurdert etter reglene i avtalen.";

    // Shown to the person, so plain sentence characters only (no markup).
    private static final Pattern SAFE_NOTE = Pattern.compile("^[\\p{L}\\p{N} .,:;%§()/'-]+$");
    private static final Pattern CODE_FENCE = Pattern.compile("^```(?:json)?\\s*(.*?)\\s*```$", Pattern.DOTALL);

    private final ChatApi api;
    private final PromptBuilder prompts;
    private final ObjectMapper mapper = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public ChatSeniorityAdvisor(ChatApi api, PromptBuilder prompts) {
        this.api = api;
        this.prompts = prompts;
    }

    @Override
    public Optional<SeniorityResult> assess(String agreementName, String rules, JobCategory job,
                                            List<ExperienceDto> experiences, SeniorityResult baseline) {
        String answer;
        try {
            answer = api.send(prompts.senioritySystemPrompt(),
                    prompts.seniorityUserPrompt(agreementName, rules, job, experiences, baseline), MAX_TOKENS);
        } catch (RuntimeException e) {
            log.warn("Seniority assessment failed, using the code's calculation: {}", e.getClass().getSimpleName());
            return Optional.empty();
        }
        Optional<SeniorityResult> result = parse(answer, experiences, baseline);
        log.info("Seniority assessment: model={}, accepted={}", api.model(), result.isPresent());
        return result;
    }

    Optional<SeniorityResult> parse(String answer, List<ExperienceDto> experiences, SeniorityResult baseline) {
        if (answer == null) {
            return Optional.empty();
        }
        String text = answer.strip();
        var fenced = CODE_FENCE.matcher(text);
        if (fenced.matches()) {
            text = fenced.group(1);
        }
        JsonNode json;
        try {
            json = mapper.readTree(text);
        } catch (Exception e) {
            return rejected("not valid JSON");
        }
        JsonNode periods = json == null ? null : json.get("periods");
        int n = experiences.size();
        if (periods == null || !periods.isArray() || periods.size() != n || baseline.perExperience().size() != n) {
            return rejected("periods missing or not one per entry");
        }
        PerExperience[] result = new PerExperience[n];
        int counted = 0;
        int possible = 0;
        for (JsonNode period : periods) {
            JsonNode index = period.get("index");
            if (index == null || !index.isInt() || index.asInt() < 0 || index.asInt() >= n || result[index.asInt()] != null) {
                return rejected("period index missing, out of range or repeated");
            }
            int i = index.asInt();
            Integer months = months(period.get("countedMonths"));
            Integer extra = months(period.get("possibleExtraMonths"));
            PerExperience base = baseline.perExperience().get(i);
            if (months == null || extra == null || months + extra > base.enteredMonths()) {
                return rejected("months missing, not whole numbers, or more than were entered");
            }
            result[i] = new PerExperience(i, months, extra, note(period.get("note")), base.enteredMonths(), base.label());
            counted += months;
            possible += extra;
        }
        int covered = coveredMonths(experiences);
        if (counted > covered || counted + possible > covered) {
            return rejected("a calendar month is counted more than once");
        }
        return Optional.of(new SeniorityResult(counted, possible, List.of(result)));
    }

    /** A whole number of months from 0 up, or null. */
    private static Integer months(JsonNode node) {
        return node != null && node.isInt() && node.asInt() >= 0 ? node.asInt() : null;
    }

    private static String note(JsonNode node) {
        if (node == null || !node.isTextual()) {
            return DEFAULT_NOTE;
        }
        String value = node.asText().replaceAll("\\s+", " ").strip();
        return value.isEmpty() || value.length() > MAX_NOTE_CHARS || !SAFE_NOTE.matcher(value).matches()
                ? DEFAULT_NOTE : value;
    }

    /** Distinct calendar months covered by all periods together: the most that can count. */
    static int coveredMonths(List<ExperienceDto> experiences) {
        Set<YearMonth> months = new HashSet<>();
        for (ExperienceDto e : experiences) {
            for (YearMonth m = e.startDate(); !m.isAfter(e.endDate()); m = m.plusMonths(1)) {
                months.add(m);
            }
        }
        return months.size();
    }

    private static <T> Optional<T> rejected(String check) {
        log.warn("Seniority assessment rejected: {}", check);
        return Optional.empty();
    }
}
