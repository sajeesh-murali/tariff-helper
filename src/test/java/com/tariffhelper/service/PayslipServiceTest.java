package com.tariffhelper.service;

import com.tariffhelper.TestPdf;
import com.tariffhelper.agreement.AgreementRepository;
import com.tariffhelper.api.dto.response.SuggestResponse;
import com.tariffhelper.domain.ConfidenceLevel;
import com.tariffhelper.domain.PayslipFields;
import com.tariffhelper.domain.SuggestionSource;
import com.tariffhelper.llm.PayslipFieldExtractor;
import com.tariffhelper.llm.PayslipFile;
import com.tariffhelper.llm.PayslipReading;
import com.tariffhelper.ocr.HeicConverter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.YearMonth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The model's reading is mocked; the service sorts out the status of each value, the agreement and the pay table. */
class PayslipServiceTest {

    private static final PayslipFields FULL = new PayslipFields("7936", 45, YearMonth.of(2015, 8),
            "Oslo kommune", "Sykepleier", BigDecimal.valueOf(80), BigDecimal.valueOf(612300));

    private final PayslipFieldExtractor extractor = mock(PayslipFieldExtractor.class);
    private final AgreementSuggestionService suggestions = mock(AgreementSuggestionService.class);
    private final AgreementRepository agreements = new AgreementRepository();
    private final PayslipService service = new PayslipService(new PayslipFilePreparer(mock(HeicConverter.class)),
            extractor, suggestions, agreements, new JobCategoryResolver());

    private PayslipService.Result parse(PayslipReading reading) {
        when(extractor.extract(any())).thenReturn(reading);
        when(suggestions.suggest(any(), any())).thenReturn(SuggestResponse.none());
        return service.parse(TestPdf.samplePayslip());
    }

    private static PayslipReading reading(PayslipFields fields, String agreementId, String jobCategory) {
        return new PayslipReading(fields, false, agreementId, ConfidenceLevel.HIGH, jobCategory);
    }

    @Test
    void theWholePreparedFileIsWhatTheModelIsSent() {
        byte[] pdf = TestPdf.samplePayslip();
        when(extractor.extract(any())).thenReturn(PayslipReading.empty());
        when(suggestions.suggest(any(), any())).thenReturn(SuggestResponse.none());

        service.parse(pdf);

        ArgumentCaptor<PayslipFile> sent = ArgumentCaptor.forClass(PayslipFile.class);
        verify(extractor).extract(sent.capture());
        assertThat(sent.getValue().mediaType()).isEqualTo("application/pdf");
        assertThat(sent.getValue().bytes()).isEqualTo(pdf);
    }

    @Test
    void everyValueTheModelReadIsMarkedAsReadAndTheRestAsNotFound() {
        PayslipFields partial = new PayslipFields(null, 45, null, "Oslo kommune", null, BigDecimal.valueOf(80), null);

        PayslipService.Result result = parse(reading(partial, null, null));

        assertThat(result.fieldStatus()).containsEntry("employerName", "ai").containsEntry("lonnstrinn", "ai")
                .containsEntry("positionPercent", "ai").containsEntry("jobTitle", "notFound")
                .containsEntry("annualSalaryFullTime", "notFound").containsEntry("stillingskode", "notFound")
                .containsEntry("ansiennitetsdato", "notFound");
        assertThat(result.fieldStatus().keySet()).containsExactlyElementsOf(PayslipFields.FIELD_NAMES);
    }

    @Test
    void aYearlySalaryCalculatedInCodeIsMarkedAsCalculated() {
        PayslipReading calculated = new PayslipReading(FULL, true, null, ConfidenceLevel.UNKNOWN, null);

        PayslipService.Result result = parse(calculated);

        assertThat(result.fieldStatus()).containsEntry("annualSalaryFullTime", PayslipService.CALCULATED)
                .containsEntry("employerName", "ai");
    }

    @Test
    void theAgreementTheModelChoseIsUsedWithItsJobCategoryAndNoSecondModelCall() {
        PayslipService.Result result = parse(reading(FULL, "oslo-kommune", "nurse"));

        assertThat(result.agreement().id()).isEqualTo("oslo-kommune");
        assertThat(result.suggestion().source()).isEqualTo(SuggestionSource.AI);
        assertThat(result.suggestion().suggestions().get(0).jobCategory()).isEqualTo("nurse");
        assertThat(result.suggestion().suggestions().get(0).confidence()).isEqualTo(ConfidenceLevel.HIGH);
        verify(suggestions, never()).suggest(anyString(), any());
    }

    @Test
    void aMissingJobCategoryIsTakenFromTheJobTitleWhenItMatches() {
        PayslipService.Result result = parse(reading(FULL, "oslo-kommune", null));

        assertThat(result.suggestion().suggestions().get(0).jobCategory()).isEqualTo("nurse");
        // KS offers lønnsgrupper: the title is never turned into one, only the model's choice is used
        assertThat(parse(reading(FULL, "ks-hta", null)).suggestion().suggestions().get(0).jobCategory()).isNull();
        assertThat(parse(reading(FULL, "ks-hta", "KS-05")).suggestion().suggestions().get(0).jobCategory())
                .isEqualTo("KS-05");
    }

    @Test
    void anAgreementWithoutRulesIsStillSuggestedSoThePageCanSayItIsNotAvailable() {
        PayslipService.Result result = parse(reading(FULL, "staten", null));

        assertThat(result.agreement().id()).isEqualTo("staten");
        assertThat(result.agreement().hasRules()).isFalse();
    }

    @Test
    void withoutAChosenAgreementTheEmployerNameIsUsedAsBefore() {
        SuggestResponse fromName = new SuggestResponse(java.util.List.of(new SuggestResponse.Suggestion("ks-hta",
                ConfidenceLevel.MEDIUM, "name", null)), SuggestionSource.RULES);
        when(extractor.extract(any())).thenReturn(reading(FULL, null, null));
        when(suggestions.suggest(eq("Oslo kommune"), eq("Sykepleier"))).thenReturn(fromName);

        PayslipService.Result result = service.parse(TestPdf.samplePayslip());

        assertThat(result.agreement().id()).isEqualTo("ks-hta");
        assertThat(result.suggestion().source()).isEqualTo(SuggestionSource.RULES);
    }

    @Test
    void noAgreementWhenNeitherTheModelNorTheEmployerNameGivesOne() {
        PayslipFields noEmployer = new PayslipFields(null, 45, null, null, null, BigDecimal.valueOf(80), null);

        PayslipService.Result result = parse(reading(noEmployer, null, null));

        assertThat(result.agreement()).isNull();
        assertThat(result.suggestion().suggestions()).isEmpty();
        verify(suggestions, never()).suggest(any(), any());
    }

    @Test
    void aZeroPercentPositionInOsloGetsItsFullTimeSalaryFromTheLonnstrinnTable() {
        PayslipFields zero = new PayslipFields("58", 31, YearMonth.of(2020, 1), "Oslo kommune", "Sykepleier", BigDecimal.valueOf(0), null);

        PayslipService.Result result = parse(reading(zero, "oslo-kommune", "nurse"));

        assertThat(result.fields().annualSalaryFullTime()).isEqualByComparingTo("606200");
        assertThat(result.fieldStatus()).containsEntry("annualSalaryFullTime", PayslipService.FROM_TABLE);
    }

    @Test
    void theTableIsNotUsedAbovezeroPercentWithoutAStepOrWhenASalaryIsPrinted() {
        PayslipFields sixty = new PayslipFields("58", 31, null, "Oslo kommune", "Sykepleier", BigDecimal.valueOf(60), null);
        PayslipFields noStep = new PayslipFields("58", null, null, "Oslo kommune", "Sykepleier", BigDecimal.valueOf(0), null);
        PayslipFields printed = new PayslipFields("58", 31, null, "Oslo kommune", "Sykepleier", BigDecimal.valueOf(0),
                BigDecimal.valueOf(612300));

        assertThat(parse(reading(sixty, "oslo-kommune", "nurse")).fields().annualSalaryFullTime()).isNull();
        assertThat(parse(reading(noStep, "oslo-kommune", "nurse")).fields().annualSalaryFullTime()).isNull();
        PayslipService.Result keep = parse(reading(printed, "oslo-kommune", "nurse"));
        assertThat(keep.fields().annualSalaryFullTime()).isEqualByComparingTo("612300");
        assertThat(keep.fieldStatus().get("annualSalaryFullTime")).isNotEqualTo(PayslipService.FROM_TABLE);
    }

    @Test
    void theTableIsOnlyUsedForAnAgreementThatHasOne() {
        PayslipFields zero = new PayslipFields("58", 31, null, "Bergen kommune", "Sykepleier", BigDecimal.valueOf(0), null);

        assertThat(parse(reading(zero, "ks-hta", "nurse")).fields().annualSalaryFullTime()).isNull();
    }
}
