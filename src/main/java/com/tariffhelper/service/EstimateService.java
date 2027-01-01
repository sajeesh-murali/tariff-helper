package com.tariffhelper.service;

import com.tariffhelper.agreement.AgreementRepository;
import com.tariffhelper.agreement.TariffRegister;
import com.tariffhelper.api.ApiExceptions.AgreementNotAvailableException;
import com.tariffhelper.api.ApiExceptions.AgreementNotDeterminedException;
import com.tariffhelper.api.ApiExceptions.AgreementNotFoundException;
import com.tariffhelper.api.ApiExceptions.InvalidRequestException;
import com.tariffhelper.api.dto.request.EstimateRequest;
import com.tariffhelper.api.dto.response.EstimateResponse;
import com.tariffhelper.api.dto.response.EstimateResponse.AgreementSuggestionInfo;
import com.tariffhelper.api.dto.response.EstimateResponse.Confidence;
import com.tariffhelper.api.dto.response.EstimateResponse.CreditedVsCounted;
import com.tariffhelper.api.dto.request.ExperienceDto;
import com.tariffhelper.api.dto.request.ScreeningDto;
import com.tariffhelper.api.dto.response.SuggestResponse;
import com.tariffhelper.domain.Agreement;
import com.tariffhelper.domain.CreditedSeniority;
import com.tariffhelper.domain.ExperienceKind;
import com.tariffhelper.domain.JobCategory;
import com.tariffhelper.domain.PrivateServiceRule;
import com.tariffhelper.domain.Rules;
import com.tariffhelper.domain.SalaryRange;
import com.tariffhelper.domain.SalaryStep;
import com.tariffhelper.domain.SeniorityResult;
import com.tariffhelper.llm.SeniorityAdvisor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Pay step, pay, difference, credited years and confidence are calculated here, in code. The months of seniority of
 * the dated work history are assessed by the LLM against the agreement's rules (column O of the tariff register, owner
 * decision) and checked in code; when there is no usable answer, or no rules text, the code's own calculation is used.
 * The LLM also helps to find the agreement and to read a payslip.
 */
@Service
public class EstimateService {

    static final String DISCLAIMER = "Dette er et anslag, ikke juridisk eller økonomisk rådgivning. "
            + "Arbeidsgiveren din tar den endelige avgjørelsen om ansiennitet og lønn.";

    static final String AI_SENIORITY_CAVEAT = "Ansienniteten for periodene med datoer er vurdert av en KI-modell ut fra "
            + "reglene i avtalen (utdrag), og kontrollert i programkoden. Lønnen er slått opp i avtalens tabeller av "
            + "programkoden. Arbeidsgiveren din avgjør ansienniteten.";

    static final String AI_SENIORITY_FAILED_CAVEAT = "Vi klarte ikke å få en KI-vurdering av arbeidshistorikken mot "
            + "avtalens regler. Ansienniteten er derfor beregnet med faste regler i programkoden.";

    static final String SCREENING_CAVEAT = "Deler av arbeidshistorikken din ble oppgitt som samlet tid uten datoer, "
            + "så dette er et foreløpig anslag. Nøyaktige start- og sluttdatoer, og dokumentasjon for hver periode, "
            + "trengs før du ber arbeidsgiveren din om å gjennomgå ansienniteten din.";

    static final String NO_POSITION_CAVEAT = "Du har ikke oppgitt fast stillingsprosent eller årslønn (for eksempel som "
            + "tilkallingsvikar). Derfor viser vi bare årslønnen etter avtalen i en 100 % stilling for ansienniteten "
            + "vi mener du har, uten sammenligning med lønnen din. Dette er ikke det du faktisk tjener. "
            + "Hva du får utbetalt avhenger av hvor mye du jobber.";

    private static final YearMonth EARLIEST_START = YearMonth.of(1950, 1);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final AgreementRepository agreements;
    private final SeniorityCalculator calculator;
    private final ScreeningSeniorityCalculator screeningCalculator;
    private final SalaryEstimator salaryEstimator;
    private final AgreementSuggestionService suggestions;
    private final JobCategoryResolver jobCategories;
    private final CreditedSeniorityCalculator creditedCalculator;
    private final ConfidenceAssessor confidenceAssessor;
    private final TariffRegister register;
    private final SeniorityAdvisor seniorityAdvisor;
    private final SuggestionFeedbackLog feedbackLog;

    public EstimateService(AgreementRepository agreements, SeniorityCalculator calculator,
                           ScreeningSeniorityCalculator screeningCalculator, SalaryEstimator salaryEstimator,
                           AgreementSuggestionService suggestions,
                           JobCategoryResolver jobCategories, CreditedSeniorityCalculator creditedCalculator,
                           ConfidenceAssessor confidenceAssessor, TariffRegister register,
                           SeniorityAdvisor seniorityAdvisor, SuggestionFeedbackLog feedbackLog) {
        this.agreements = agreements;
        this.calculator = calculator;
        this.screeningCalculator = screeningCalculator;
        this.salaryEstimator = salaryEstimator;
        this.suggestions = suggestions;
        this.jobCategories = jobCategories;
        this.creditedCalculator = creditedCalculator;
        this.confidenceAssessor = confidenceAssessor;
        this.register = register;
        this.seniorityAdvisor = seniorityAdvisor;
        this.feedbackLog = feedbackLog;
    }

    private record AgreementChoice(Agreement agreement, AgreementSuggestionInfo suggestion) {
    }

    private record JobChoice(JobCategory job, JobCategoryBasis basis) {
    }

    public EstimateResponse estimate(EstimateRequest request) {
        validatePayslipDate(request);
        AgreementChoice choice = chooseAgreement(request);
        Agreement agreement = choice.agreement();
        if (!agreement.hasRules()) {
            throw new AgreementNotAvailableException(agreement.name(), agreement.unavailableReason());
        }
        JobChoice jobChoice = chooseJobCategory(request, agreement);
        JobCategory job = jobChoice.job();
        validateExperiences(request, job, agreement.rules());
        validateScreening(request.screening());

        SeniorityResult byCode = calculator.calculate(request.experiences(), job, agreement.rules());
        Optional<String> rulesText = register.findByAgreementId(agreement.id())
                .map(TariffRegister.Entry::ansiennitetsregler).filter(r -> !r.isBlank());
        boolean modelAssessmentTried = seniorityAdvisor.active() && rulesText.isPresent()
                && !request.experiences().isEmpty();
        Optional<SeniorityResult> byModel = modelAssessmentTried
                ? seniorityAdvisor.assess(agreement.name(), rulesText.get(), job, request.experiences(), byCode)
                : Optional.empty();
        SeniorityResult dated = byModel.orElse(byCode);
        int datedCount = request.experiences().size();
        SeniorityResult seniority = screeningCalculator.combine(dated, datedCount, request.screening(), job,
                agreement.rules());
        ScreeningSeniorityCalculator.Info screening = screeningCalculator.describe(request.screening(), datedCount > 0);

        List<SalaryStep> ladder = agreement.salaryLadders().get(job.salaryGroup());
        if (ladder == null) {
            throw new IllegalStateException("No salary ladder for the job category");
        }
        SalaryRange minimum = salaryEstimator.rangeFor(ladder, seniority);

        // Pay is compared at 100%: a 50% position earns half of the full-time figure.
        // Without a fixed position (0% or missing) or without a salary there is nothing to compare with.
        boolean comparable = request.positionPercent() != null && request.positionPercent().signum() > 0
                && request.currentAnnualSalary() != null;
        BigDecimal currentFullTime = null;
        SalaryRange difference = null;
        if (comparable) {
            currentFullTime = request.currentAnnualSalary()
                    .multiply(HUNDRED)
                    .divide(request.positionPercent(), 0, RoundingMode.HALF_UP);
            difference = new SalaryRange(
                    minimum.min().subtract(currentFullTime),
                    minimum.max().subtract(currentFullTime));
        }

        CreditedSeniority credited = creditedCalculator.calculate(
                ladder, request.lonnstrinn(), request.ansiennitetsdato(), YearMonth.now());
        Confidence confidence = confidenceAssessor.assess(choice.suggestion(), seniority, jobChoice.basis(), credited,
                screening);
        CreditedVsCounted creditedVsCounted = credited.compared()
                ? new CreditedVsCounted(credited.creditedYears(), seniority.countedYears(), credited.basis(),
                        seniority.countedYears().subtract(credited.creditedYears()).max(BigDecimal.ZERO))
                : null;

        List<String> caveats = new ArrayList<>();
        if (!comparable) {
            caveats.add(NO_POSITION_CAVEAT);
        }
        if (job.note() != null && !job.note().isBlank()) {
            caveats.add(job.note().trim());
        }
        caveats.addAll(agreement.caveats());
        if (byModel.isPresent()) {
            caveats.add(AI_SENIORITY_CAVEAT);
        } else if (modelAssessmentTried) {
            caveats.add(AI_SENIORITY_FAILED_CAVEAT);
        }
        if (screening.used()) {
            caveats.add(SCREENING_CAVEAT);
        }

        recordSuggestionFeedback(request, agreement, job);
        return new EstimateResponse(
                agreement.name(),
                agreement.effectiveFrom(),
                job.label(),
                job.salaryGroup(),
                currentFullTime,
                seniority.countedYears(),
                seniority.countedYearsIfAllAccepted(),
                seniority.enteredYears(),
                minimum,
                difference,
                seniority.perExperience(),
                caveats,
                DISCLAIMER,
                choice.suggestion(),
                confidence,
                creditedVsCounted);
    }

    /** Keeps the AI's suggestion next to the person's final choice, when the form carried a suggestion. */
    private void recordSuggestionFeedback(EstimateRequest request, Agreement agreement, JobCategory job) {
        if (request.suggestedAgreementId() != null || request.suggestedJobCategory() != null) {
            feedbackLog.record(request.suggestedAgreementId(), agreement.id(), request.suggestedJobCategory(), job.id());
        }
    }

    /** The agreement given, or else the one suggested from the employer name (shown as assumed). */
    private AgreementChoice chooseAgreement(EstimateRequest request) {
        if (!isBlank(request.agreementId())) {
            Agreement agreement = agreements.findById(request.agreementId())
                    .orElseThrow(() -> new AgreementNotFoundException(request.agreementId()));
            return new AgreementChoice(agreement, null);
        }
        if (isBlank(request.employerName())) {
            throw new InvalidRequestException("agreementId or employerName is required");
        }
        SuggestResponse response = suggestions.suggest(request.employerName(), request.jobTitle());
        Optional<Agreement> suggested = response.suggestions().stream().findFirst()
                .flatMap(s -> agreements.findById(s.agreementId()));
        if (suggested.isEmpty()) {
            throw new AgreementNotDeterminedException(availableAgreementIds());
        }
        SuggestResponse.Suggestion top = response.suggestions().get(0);
        return new AgreementChoice(suggested.get(),
                new AgreementSuggestionInfo(top.agreementId(), top.confidence(), response.source(), true));
    }

    /** The job category given, or else derived from the stillingskode, then from the job title. */
    private JobChoice chooseJobCategory(EstimateRequest request, Agreement agreement) {
        if (!isBlank(request.jobCategory())) {
            JobCategory job = agreement.findJobCategory(request.jobCategory())
                    .orElseThrow(() -> new InvalidRequestException("jobCategory is not valid for this agreement. "
                            + "Options: " + categoryIds(agreement)));
            return new JobChoice(job, JobCategoryBasis.GIVEN);
        }
        Optional<String> byCode = jobCategories.fromStillingskode(agreement, request.stillingskode());
        if (byCode.isPresent()) {
            return new JobChoice(agreement.findJobCategory(byCode.get()).orElseThrow(), JobCategoryBasis.STILLINGSKODE);
        }
        Optional<String> byTitle = jobCategories.fromJobTitle(agreement, request.jobTitle());
        if (byTitle.isPresent()) {
            return new JobChoice(agreement.findJobCategory(byTitle.get()).orElseThrow(), JobCategoryBasis.JOB_TITLE);
        }
        throw new InvalidRequestException("jobCategory is required and could not be derived from stillingskode "
                + "or jobTitle. Options for this agreement: " + categoryIds(agreement));
    }

    private List<String> availableAgreementIds() {
        return agreements.findAll().stream().filter(Agreement::hasRules).map(Agreement::id).toList();
    }

    private static String categoryIds(Agreement agreement) {
        return String.join(", ", agreement.jobCategories().stream().map(JobCategory::id).toList());
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** Messages name the field only, never the submitted value. */
    private static void validatePayslipDate(EstimateRequest request) {
        YearMonth date = request.ansiennitetsdato();
        if (date != null && (date.isBefore(EARLIEST_START) || date.isAfter(YearMonth.now()))) {
            throw new InvalidRequestException("ansiennitetsdato must be between 1950-01 and the current month");
        }
    }

    /** Messages name the field only, never the submitted values. */
    private static void validateScreening(ScreeningDto screening) {
        if (screening == null) {
            return;
        }
        checkOwnFirm(screening.workInNorway(), "workInNorway");
        checkOwnFirm(screening.workAbroad(), "workAbroad");
        ScreeningDto.OtherHomeAnswer other = screening.otherHome();
        if (other != null && ScreeningDto.months(other.duration()) > 0
                && other.type() != ExperienceKind.CARE_WORK && other.type() != ExperienceKind.HOME_WORK) {
            throw new InvalidRequestException("screening.otherHome.type must be care_work or home_work");
        }
    }

    private static void checkOwnFirm(ScreeningDto.WorkAnswer answer, String field) {
        if (answer != null && ScreeningDto.months(answer.selfEmployed()) > ScreeningDto.months(answer.duration())) {
            throw new InvalidRequestException("screening." + field + ".selfEmployed is longer than the total time");
        }
    }

    /** Messages name the entry number only, never the submitted values. */
    private void validateExperiences(EstimateRequest request, JobCategory job, Rules rules) {
        YearMonth now = YearMonth.now();
        List<ExperienceDto> list = request.experiences();
        for (int i = 0; i < list.size(); i++) {
            ExperienceDto e = list.get(i);
            if (e.startDate().isBefore(EARLIEST_START) || e.endDate().isAfter(now)) {
                throw new InvalidRequestException(
                        "experiences[" + i + "]: dates must be between 1950-01 and the current month");
            }
            if (rules.privateService() == PrivateServiceRule.BY_EDUCATION_REQUIREMENT
                    && job.requiresEducation() && e.kind() == ExperienceKind.PRIVATE_SERVICE
                    && e.relevance() == null) {
                throw new InvalidRequestException("experiences[" + i + "].relevance is required for private "
                        + "service when the position requires education");
            }
        }
    }
}
