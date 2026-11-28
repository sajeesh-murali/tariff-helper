package com.tariffhelper.service;

import com.tariffhelper.agreement.AgreementRepository;
import com.tariffhelper.api.dto.response.SuggestResponse;
import com.tariffhelper.domain.Agreement;
import com.tariffhelper.domain.PayslipFields;
import com.tariffhelper.domain.SuggestionSource;
import com.tariffhelper.llm.PayslipFieldExtractor;
import com.tariffhelper.llm.PayslipReading;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Payslip (PDF or picture) to form values and a suggested agreement: the file is sent to the model, which reads the
 * values and chooses the most probable agreement; every value is then checked in code (see
 * {@link com.tariffhelper.llm.ChatPayslipFieldExtractor}). The code, not the model, works out a yearly salary from a
 * monthly one, and looks up the full-time pay of a 0% position in the agreement's pay table.
 *
 * The file is never stored. The whole payslip is sent to the AI provider, and nowhere else.
 */
@Service
public class PayslipService {

    private static final Logger log = LoggerFactory.getLogger(PayslipService.class);

    /** The model read the value off the payslip. */
    public static final String READ = "ai";
    /** The value was not on the payslip (or did not pass the checks); the person fills it in. */
    public static final String NOT_FOUND = "notFound";
    /** The value was not on the payslip; it was looked up in the agreement's pay table from the lønnstrinn. */
    public static final String FROM_TABLE = "table";
    /** The value was worked out in code from other values on the payslip (a monthly salary times 12). */
    public static final String CALCULATED = "calculated";

    /**
     * @param suggestion  the suggested agreement, or {@link SuggestResponse#none()}; agreement is null when none
     * @param fieldStatus for each form value: "ai" (the model read it from the payslip, and it passed the checks),
     *                    "calculated" (worked out in code from a monthly salary), "table" (looked up in the
     *                    agreement's pay table) or "notFound"
     */
    public record Result(PayslipFields fields, SuggestResponse suggestion, Agreement agreement,
                         Map<String, String> fieldStatus) {
    }

    private final PayslipFilePreparer preparer;
    private final PayslipFieldExtractor extractor;
    private final AgreementSuggestionService suggestions;
    private final AgreementRepository agreements;
    private final JobCategoryResolver jobCategories;

    public PayslipService(PayslipFilePreparer preparer, PayslipFieldExtractor extractor,
                          AgreementSuggestionService suggestions, AgreementRepository agreements,
                          JobCategoryResolver jobCategories) {
        this.preparer = preparer;
        this.extractor = extractor;
        this.suggestions = suggestions;
        this.agreements = agreements;
        this.jobCategories = jobCategories;
    }

    public Result parse(byte[] file) {
        return parse(file, null);
    }

    /** @param password for a password-protected PDF, or null; used only to open the file, never stored or logged */
    public Result parse(byte[] file, String password) {
        PayslipReading reading = extractor.extract(preparer.prepare(file, password));
        PayslipFields fields = reading.fields();
        Map<String, String> status = new LinkedHashMap<>();
        for (String field : PayslipFields.FIELD_NAMES) {
            status.put(field, !fields.has(field) ? NOT_FOUND
                    : "annualSalaryFullTime".equals(field) && reading.salaryCalculated() ? CALCULATED : READ);
        }
        log.info("Payslip read: foundInTotal={}, salaryCalculated={}", fields.foundCount(), reading.salaryCalculated());

        SuggestResponse suggestion = chosenAgreement(reading, fields);
        Agreement agreement = suggestion.suggestions().stream().findFirst()
                .flatMap(top -> agreements.findById(top.agreementId())).orElse(null);
        // A 0% position (called in when needed) has no yearly salary on the slip; the agreement's pay table gives it.
        if (agreement != null && fields.annualSalaryFullTime() == null && fields.lonnstrinn() != null
                && fields.positionPercent() != null && fields.positionPercent().signum() == 0) {
            Optional<Integer> fromTable = agreement.annualSalaryForStep(fields.lonnstrinn());
            if (fromTable.isPresent()) {
                fields = fields.withAnnualSalaryFullTime(BigDecimal.valueOf(fromTable.get()));
                status.put("annualSalaryFullTime", FROM_TABLE);
            }
        }
        return new Result(fields, suggestion, agreement, status);
    }

    /**
     * The agreement the model chose from the payslip (already checked against the list of agreements), with the job
     * category it chose or, failing that, the one the job title matches. Without a choice, the agreement is
     * suggested from the employer name as before.
     */
    private SuggestResponse chosenAgreement(PayslipReading reading, PayslipFields fields) {
        Optional<Agreement> chosen = Optional.ofNullable(reading.agreementId()).flatMap(agreements::findById);
        if (chosen.isPresent()) {
            Agreement agreement = chosen.get();
            String category = reading.jobCategory() != null ? reading.jobCategory()
                    : jobCategories.fromJobTitle(agreement, fields.jobTitle()).orElse(null);
            return new SuggestResponse(List.of(new SuggestResponse.Suggestion(agreement.id(),
                    reading.agreementConfidence(), "Chosen from the payslip.", category)), SuggestionSource.AI);
        }
        return fields.employerName() == null ? SuggestResponse.none()
                : suggestions.suggest(fields.employerName(), fields.jobTitle());
    }
}
