package com.tariffhelper.service;

import com.tariffhelper.domain.Agreement;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Derives a job category from a job title or an Oslo stillingskode (Oslo kommune only). Only ever returns a category id
 * that exists in the given agreement.
 */
@Component
public class JobCategoryResolver {

    // Only for Oslo kommune, the one agreement whose job categories come from its own file. The other agreements offer
    // lønnsgrupper from the tariff register, and the model suggests one of them from the payslip.
    // Longest keyword first, so "spesialsykepleier" wins over "sykepleier".
    private static final List<Map.Entry<String, String>> TITLE_KEYWORDS = List.of(
            Map.entry("spesialsykepleier", "specialist_nurse"),
            Map.entry("sykepleier", "nurse"),
            Map.entry("nurse", "nurse"));

    // Oslo kommune stillingskoder, as named in the job category labels of oslo-kommune.yaml.
    private static final Map<String, Map<String, String>> STILLINGSKODER = Map.of(
            "oslo-kommune", Map.of(
                    "58", "nurse",
                    "59", "specialist_nurse",
                    "60", "specialist_nurse",
                    "61", "specialist_nurse",
                    "94", "clinical_nurse"));

    private static final Pattern PRINTED_OSLO_CODE = Pattern.compile("^00(\\d{2})000$");

    public Optional<String> fromJobTitle(Agreement agreement, String jobTitle) {
        if (jobTitle == null || jobTitle.isBlank()) {
            return Optional.empty();
        }
        String title = AgreementMatcher.normalise(jobTitle);
        return TITLE_KEYWORDS.stream()
                .filter(e -> title.contains(e.getKey()))
                .map(Map.Entry::getValue)
                .findFirst()
                .filter(id -> agreement.findJobCategory(id).isPresent());
    }

    public Optional<String> fromStillingskode(Agreement agreement, String stillingskode) {
        if (stillingskode == null || stillingskode.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(STILLINGSKODER.getOrDefault(agreement.id(), Map.of())
                        .get(shortCode(stillingskode.strip())))
                .filter(id -> agreement.findJobCategory(id).isPresent());
    }

    /** Oslo payslips print the code in a seven-digit form, "0058000" for stillingskode 58. */
    private static String shortCode(String code) {
        Matcher printed = PRINTED_OSLO_CODE.matcher(code);
        return printed.matches() ? printed.group(1) : code;
    }
}
