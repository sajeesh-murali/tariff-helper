package com.tariffhelper.llm;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tariffhelper.agreement.AgreementRepository;
import com.tariffhelper.api.FormText;
import com.tariffhelper.domain.Agreement;
import com.tariffhelper.domain.ConfidenceLevel;
import com.tariffhelper.domain.PayslipFields;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.YearMonth;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Sends the uploaded payslip (PDF or picture) to the configured model and asks it to copy the form values out and
 * choose the most probable agreement. The model only reads: every value is checked on its own before it is used.
 * Numbers must be in range, free text must pass the form's character whitelist and length, and the agreement and job
 * category must be on the lists in the agreement files. A value that fails is left null. The yearly salary is
 * calculated here in code from a monthly salary when the payslip prints no yearly one; the model never produces a
 * salary figure of its own. This never throws.
 *
 * Privacy: the payslip and the model's answer are never logged, only which check failed.
 */
public class ChatPayslipFieldExtractor implements PayslipFieldExtractor {

    private static final Logger log = LoggerFactory.getLogger(ChatPayslipFieldExtractor.class);

    /**
     * Room for the model's own thinking as well as the small JSON answer. It is a ceiling, not a cost: only the tokens
     * actually used are paid for, while a ceiling that is too low cuts the answer off and nothing is read.
     */
    static final int MAX_TOKENS = 16000;
    // Same limits as the estimate form, so a value accepted here is accepted there.
    static final int MAX_EMPLOYER_CHARS = 100;
    static final int MAX_JOB_TITLE_CHARS = 60;
    static final long MAX_ANNUAL_SALARY = 5_000_000L;
    /** A yearly salary below this is not a salary, so a monthly figure that gives less is refused. */
    static final long MIN_CALCULATED_ANNUAL_SALARY = 10_000L;

    private static final YearMonth EARLIEST = YearMonth.of(1950, 1);
    private static final Pattern CODE_FENCE = Pattern.compile("^```(?:json)?\\s*(.*?)\\s*```$", Pattern.DOTALL);
    private static final Pattern STILLINGSKODE = Pattern.compile("^\\d{1,7}$");
    private static final Pattern YEAR_MONTH = Pattern.compile("^\\d{4}-\\d{2}$");
    private static final Pattern DECIMAL_TEXT = Pattern.compile("^\\d{1,8}([.,]\\d{1,2}0*)?$");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final Pattern FORM_TEXT = Pattern.compile(FormText.REGEX);

    private final ChatApi api;
    private final PromptBuilder prompts;
    private final AgreementRepository agreements;
    private final ObjectMapper mapper = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    public ChatPayslipFieldExtractor(ChatApi api, PromptBuilder prompts, AgreementRepository agreements) {
        this.api = api;
        this.prompts = prompts;
        this.agreements = agreements;
    }

    @Override
    public PayslipReading extract(PayslipFile payslip) {
        String answer;
        try {
            answer = api.sendFile(prompts.payslipSystemPrompt(agreements.findAll()), prompts.payslipUserPrompt(),
                    payslip.mediaType(), payslip.bytes(), MAX_TOKENS);
        } catch (RuntimeException e) {
            log.warn("Payslip extraction failed, returning nothing: {}", e.getClass().getSimpleName());
            return PayslipReading.empty();
        }
        PayslipReading result = parse(answer);
        log.info("Payslip extraction: model={}, fieldsAccepted={}, salaryCalculated={}, agreementChosen={}",
                api.model(), result.fields().foundCount(), result.salaryCalculated(), result.agreementId() != null);
        return result;
    }

    PayslipReading parse(String answer) {
        if (answer == null) {
            return PayslipReading.empty();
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
        if (json == null || !json.isObject()) {
            return rejected("not a JSON object");
        }
        BigDecimal percent = percent(json.get("positionPercent"));
        BigDecimal annual = wholeNumber("annualSalaryFullTime", json.get("annualSalaryFullTime"),
                1, MAX_ANNUAL_SALARY);
        boolean calculated = false;
        // A 0 % position is paid by the hour: any monthly figure is a sum of hours worked, never a salary to scale up.
        if (annual == null && (percent == null || percent.signum() != 0)) {
            annual = yearlyFromMonthly(json.get("monthlySalaryFullTime"), json.get("monthlySalaryPaid"), percent);
            calculated = annual != null;
        }
        PayslipFields fields = new PayslipFields(
                stillingskode(json.get("stillingskode")),
                integer("lonnstrinn", json.get("lonnstrinn"), 1, 100),
                ansiennitetsdato(json.get("ansiennitetsdato")),
                freeText("employerName", json.get("employerName"), MAX_EMPLOYER_CHARS),
                freeText("jobTitle", json.get("jobTitle"), MAX_JOB_TITLE_CHARS),
                percent,
                annual);
        Optional<Agreement> agreement = agreement(json.get("agreementId"));
        String jobCategory = agreement.flatMap(a -> jobCategory(a, json.get("jobCategory"))).orElse(null);
        return new PayslipReading(fields, calculated, agreement.map(Agreement::id).orElse(null),
                agreement.isPresent() ? confidence(json.get("agreementConfidence")) : ConfidenceLevel.UNKNOWN,
                jobCategory);
    }

    /**
     * The yearly full-time salary from a monthly salary, worked out here and not by the model. A full-time monthly
     * figure times 12; otherwise the monthly amount paid for the person's own position, divided by the position
     * percentage to get the full-time month, times 12. Without a percentage of 1 to 100 nothing is guessed.
     */
    private static BigDecimal yearlyFromMonthly(JsonNode fullTimeNode, JsonNode paidNode, BigDecimal percent) {
        BigDecimal fullTime = amountWithOre("monthlySalaryFullTime", fullTimeNode);
        BigDecimal monthFullTime = fullTime;
        if (monthFullTime == null) {
            BigDecimal paid = amountWithOre("monthlySalaryPaid", paidNode);
            if (paid == null || percent == null || percent.compareTo(BigDecimal.ONE) < 0) {
                return null;
            }
            monthFullTime = paid.multiply(BigDecimal.valueOf(100)).divide(percent, 6, RoundingMode.HALF_UP);
        }
        BigDecimal yearly = monthFullTime.multiply(BigDecimal.valueOf(12)).setScale(0, RoundingMode.HALF_UP);
        if (yearly.longValue() < MIN_CALCULATED_ANNUAL_SALARY || yearly.longValue() > MAX_ANNUAL_SALARY) {
            return skipped("calculated yearly salary");
        }
        return yearly;
    }

    private static String stillingskode(JsonNode node) {
        String value = digits(node);
        if (value == null) {
            return null;
        }
        return STILLINGSKODE.matcher(value).matches() ? value : skipped("stillingskode");
    }

    private static Integer integer(String field, JsonNode node, int min, int max) {
        String value = digits(node);
        if (value == null) {
            return null;
        }
        if (!value.matches("\\d{1,3}")) {
            return skipped(field);
        }
        int number = Integer.parseInt(value);
        return number >= min && number <= max ? Integer.valueOf(number) : skipped(field);
    }

    private static BigDecimal wholeNumber(String field, JsonNode node, long min, long max) {
        String value = digits(node);
        if (value == null) {
            return null;
        }
        if (!value.matches("\\d{1,8}")) {
            return skipped(field);
        }
        long amount = Long.parseLong(value);
        return amount >= min && amount <= max ? BigDecimal.valueOf(amount) : skipped(field);
    }

    /** The position percentage, 0 to 100 with up to two decimals ("91,62" on the payslip). */
    private static BigDecimal percent(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        BigDecimal value = twoDecimals(node);
        return value != null && value.compareTo(HUNDRED) <= 0 ? value : skipped("positionPercent");
    }

    /** A monthly amount in NOK, with the øre when they are printed. */
    private static BigDecimal amountWithOre(String field, JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        BigDecimal value = twoDecimals(node);
        return value != null && value.compareTo(BigDecimal.ONE) >= 0
                && value.compareTo(BigDecimal.valueOf(MAX_ANNUAL_SALARY)) <= 0 ? value : skipped(field);
    }

    /**
     * A number, or a string of digits with a comma or a point, that is not negative and has at most two decimals;
     * otherwise null. Zeros at the end are dropped, so 80.00 is 80.
     */
    private static BigDecimal twoDecimals(JsonNode node) {
        BigDecimal value;
        if (node.isNumber()) {
            value = node.decimalValue();
        } else if (node.isTextual() && DECIMAL_TEXT.matcher(node.asText().strip()).matches()) {
            value = new BigDecimal(node.asText().strip().replace(',', '.'));
        } else {
            return null;
        }
        value = value.stripTrailingZeros();
        if (value.signum() < 0 || value.scale() > 2) {
            return null;
        }
        // Never a negative scale: 100 must be written as 100, not 1E+2.
        return value.scale() < 0 ? value.setScale(0) : value;
    }

    private static YearMonth ansiennitetsdato(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual() || !YEAR_MONTH.matcher(node.asText()).matches()) {
            return skipped("ansiennitetsdato");
        }
        YearMonth date;
        try {
            date = YearMonth.parse(node.asText());
        } catch (Exception e) {
            return skipped("ansiennitetsdato");
        }
        return date.isBefore(EARLIEST) || date.isAfter(YearMonth.now()) ? skipped("ansiennitetsdato") : date;
    }

    /** Employer name or job title: form-safe characters and within the form's length. */
    private static String freeText(String field, JsonNode node, int maxChars) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            return skipped(field);
        }
        String value = node.asText().replaceAll("\\s+", " ").strip();
        if (value.length() < 2 || value.length() > maxChars || !FORM_TEXT.matcher(value).matches()) {
            return skipped(field);
        }
        return value;
    }

    /** The agreement must be one of the agreements the application knows; "unknown" or anything else gives none. */
    private Optional<Agreement> agreement(JsonNode node) {
        if (node == null || !node.isTextual()) {
            return Optional.empty();
        }
        Optional<Agreement> found = agreements.findById(node.asText().strip());
        if (found.isEmpty() && !"unknown".equalsIgnoreCase(node.asText().strip())) {
            skipped("agreementId");
        }
        return found;
    }

    private static Optional<String> jobCategory(Agreement agreement, JsonNode node) {
        if (node == null || node.isNull()) {
            return Optional.empty();
        }
        if (!node.isTextual() || agreement.findJobCategory(node.asText().strip()).isEmpty()) {
            skipped("jobCategory");
            return Optional.empty();
        }
        return Optional.of(node.asText().strip());
    }

    private static ConfidenceLevel confidence(JsonNode node) {
        if (node == null || !node.isTextual()) {
            return ConfidenceLevel.LOW;
        }
        return switch (node.asText().strip().toLowerCase(Locale.ROOT)) {
            case "high" -> ConfidenceLevel.HIGH;
            case "medium" -> ConfidenceLevel.MEDIUM;
            default -> ConfidenceLevel.LOW;
        };
    }

    /** A number or digit string as text, or null when the model said null or gave nothing. */
    private static String digits(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isIntegralNumber()) {
            return node.asText();
        }
        return node.isTextual() ? node.asText().strip() : "?";
    }

    private static <T> T skipped(String field) {
        log.warn("Payslip value skipped: {} failed a check", field);
        return null;
    }

    private static PayslipReading rejected(String check) {
        log.warn("Payslip extraction rejected: {}", check);
        return PayslipReading.empty();
    }
}
