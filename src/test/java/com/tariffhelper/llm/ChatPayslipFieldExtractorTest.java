package com.tariffhelper.llm;

import com.tariffhelper.agreement.AgreementRepository;
import com.tariffhelper.agreement.TariffRegister;
import com.tariffhelper.domain.ConfidenceLevel;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.YearMonth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The model is mocked. Every value it returns is checked in code; these tests are about those checks. */
class ChatPayslipFieldExtractorTest {

    private static final PayslipFile PDF =
            new PayslipFile("application/pdf", "%PDF-1.4 invented".getBytes(StandardCharsets.US_ASCII));

    private final ChatApi api = mock(ChatApi.class);
    private final AgreementRepository agreements = new AgreementRepository();
    private final TariffRegister register = new TariffRegister();

    private PayslipReading read(String answer) {
        when(api.model()).thenReturn("claude-sonnet-5-5");
        when(api.sendFile(anyString(), anyString(), anyString(), any(), anyInt())).thenReturn(answer);
        return new ChatPayslipFieldExtractor(api, new PromptBuilder(), agreements, register).extract(PDF);
    }

    private static String json(String... pairs) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < pairs.length; i += 2) {
            sb.append(i == 0 ? "" : ",").append('"').append(pairs[i]).append("\":").append(pairs[i + 1]);
        }
        return sb.append('}').toString();
    }

    @Test
    void aFullAnswerFillsEveryValueAndTheAgreement() {
        PayslipReading reading = read(json("employerName", "\"Oslo kommune\"", "jobTitle", "\"Sykepleier\"",
                "annualSalaryFullTime", "612300", "positionPercent", "80", "ansiennitetsdato", "\"2015-08\"",
                "lonnstrinn", "45", "stillingskode", "\"7936\"", "tariffavtaleId", "\"OSLO-2026\"",
                "agreementConfidence", "\"high\"", "jobCategory", "\"nurse\""));

        assertThat(reading.fields().employerName()).isEqualTo("Oslo kommune");
        assertThat(reading.fields().jobTitle()).isEqualTo("Sykepleier");
        assertThat(reading.fields().annualSalaryFullTime()).isEqualByComparingTo("612300");
        assertThat(reading.fields().positionPercent()).isEqualByComparingTo("80");
        assertThat(reading.fields().ansiennitetsdato()).isEqualTo(YearMonth.of(2015, 8));
        assertThat(reading.fields().lonnstrinn()).isEqualTo(45);
        assertThat(reading.fields().stillingskode()).isEqualTo("7936");
        assertThat(reading.salaryCalculated()).isFalse();
        assertThat(reading.agreementId()).isEqualTo("oslo-kommune"); // chosen as register row OSLO-2026
        assertThat(reading.agreementConfidence()).isEqualTo(ConfidenceLevel.HIGH);
        assertThat(reading.jobCategory()).isEqualTo("nurse");
    }

    @Test
    void theWholeFileIsSentWithTheSystemAndUserPrompts() {
        read(json("employerName", "\"Oslo kommune\""));

        ArgumentCaptor<String> system = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
        verify(api).sendFile(system.capture(), user.capture(), eq("application/pdf"), eq(PDF.bytes()),
                eq(ChatPayslipFieldExtractor.MAX_TOKENS));
        assertThat(system.getValue()).contains("Id: OSLO-2026").contains("Id: KS-2026").contains("lonnstrinn")
                .contains("Sykehjemsetaten"); // from column F of the register: typical employers of Oslo kommune
        assertThat(user.getValue()).contains("payslip");
    }

    @Test
    void aYearlySalaryIsCalculatedInCodeFromAFullTimeMonthlySalary() {
        PayslipReading reading = read(json("monthlySalaryFullTime", "48000", "positionPercent", "80"));

        assertThat(reading.fields().annualSalaryFullTime()).isEqualByComparingTo("576000");
        assertThat(reading.salaryCalculated()).isTrue();
    }

    @Test
    void aMonthlySalaryPaidForThePositionIsDividedByThePercentageBeforeTimesTwelve() {
        PayslipReading reading = read(json("monthlySalaryPaid", "38400", "positionPercent", "80"));

        // 38 400 / 80 % = 48 000 a month in a full position, 576 000 a year
        assertThat(reading.fields().annualSalaryFullTime()).isEqualByComparingTo("576000");
        assertThat(reading.salaryCalculated()).isTrue();
    }

    @Test
    void aMonthlySalaryPaidWithoutAPositionPercentageIsNeverGuessedAtAndZeroPercentIsNotUsed() {
        assertThat(read(json("monthlySalaryPaid", "38400")).fields().annualSalaryFullTime()).isNull();
        assertThat(read(json("monthlySalaryPaid", "38400", "positionPercent", "0")).fields().annualSalaryFullTime())
                .isNull();
    }

    @Test
    void atZeroPercentNoYearlySalaryIsCalculatedFromAMonthlyFigureEither() {
        PayslipReading reading = read(json("monthlySalaryFullTime", "13401", "positionPercent", "0"));

        assertThat(reading.fields().annualSalaryFullTime()).isNull();
        assertThat(reading.salaryCalculated()).isFalse();
    }

    @Test
    void aYearlySalaryPrintedOnThePayslipIsNeverReplacedByACalculation() {
        PayslipReading reading = read(json("annualSalaryFullTime", "612300", "monthlySalaryFullTime", "40000"));

        assertThat(reading.fields().annualSalaryFullTime()).isEqualByComparingTo("612300");
        assertThat(reading.salaryCalculated()).isFalse();
    }

    @Test
    void aMonthlyFigureThatGivesNoSensibleYearlySalaryIsRefused() {
        assertThat(read(json("monthlySalaryFullTime", "500")).fields().annualSalaryFullTime()).isNull();
        assertThat(read(json("monthlySalaryFullTime", "900000")).fields().annualSalaryFullTime()).isNull();
    }

    @Test
    void numbersMayComeAsDigitStringsButNothingElseIsAccepted() {
        PayslipReading reading = read(json("annualSalaryFullTime", "\"612300\"", "positionPercent", "\"80\"",
                "lonnstrinn", "\"45\""));

        assertThat(reading.fields().annualSalaryFullTime()).isEqualByComparingTo("612300");
        assertThat(reading.fields().positionPercent()).isEqualByComparingTo("80");
        assertThat(reading.fields().lonnstrinn()).isEqualTo(45);

        PayslipReading bad = read(json("annualSalaryFullTime", "\"612 300 kr\"", "positionPercent", "\"eighty\"",
                "lonnstrinn", "[45]"));
        assertThat(bad.fields().foundCount()).isZero();
    }

    @Test
    void valuesOutsideTheirRangeAreDropped() {
        PayslipReading reading = read(json("positionPercent", "150", "lonnstrinn", "0",
                "annualSalaryFullTime", "9000000", "stillingskode", "\"12345678\"",
                "ansiennitetsdato", "\"1949-12\""));

        assertThat(reading.fields().foundCount()).isZero();
        assertThat(read(json("lonnstrinn", "101")).fields().lonnstrinn()).isNull();
    }

    @Test
    void aPositionPercentageMayHaveUpToTwoDecimalsWrittenWithAPointOrAComma() {
        for (String printed : new String[] {"91.62", "\"91.62\"", "\"91,62\"", "91.620"}) {
            assertThat(read(json("positionPercent", printed)).fields().positionPercent())
                    .as(printed).isEqualTo(new java.math.BigDecimal("91.62"));
        }
        // Written as 100, never as 1E+2.
        assertThat(read(json("positionPercent", "100.00")).fields().positionPercent().toString()).isEqualTo("100");
        for (String refused : new String[] {"91.625", "100.01", "-1", "\"91,62 %\"", "true"}) {
            assertThat(read(json("positionPercent", refused)).fields().positionPercent()).as(refused).isNull();
        }
    }

    @Test
    void aShiftWorkPayslipWithADecimalPercentageAndOreGivesTheExactYearlySalary() {
        // 34 983,33 a month in a full position is 419 799,96 a year, 419 800 in whole kroner
        PayslipReading fullTime = read(json("monthlySalaryFullTime", "34983.33", "positionPercent", "91.62"));
        assertThat(fullTime.fields().annualSalaryFullTime()).isEqualByComparingTo("419800");

        // 32 051,73 paid for 91,62 % is the same full-time month
        PayslipReading paid = read(json("monthlySalaryPaid", "\"32051,73\"", "positionPercent", "91.62"));
        assertThat(paid.fields().annualSalaryFullTime()).isEqualByComparingTo("419800");
        assertThat(paid.fields().currentAnnualSalary()).isEqualByComparingTo("384621");
    }

    @Test
    void aYearlySalaryWithOreIsAcceptedAndRoundedToWholeKronerByTheCode() {
        for (String printed : new String[] {"612300.50", "\"612300,50\"", "612300.5"}) {
            assertThat(read(json("annualSalaryFullTime", printed)).fields().annualSalaryFullTime())
                    .as(printed).isEqualTo(new java.math.BigDecimal("612301"));
        }
        assertThat(read(json("annualSalaryFullTime", "612300.00")).fields().annualSalaryFullTime())
                .isEqualTo(new java.math.BigDecimal("612300"));
        assertThat(read(json("annualSalaryFullTime", "612300.505")).fields().annualSalaryFullTime()).isNull();
    }

    @Test
    void aPayStepWrittenWithZeroDecimalsIsAcceptedButRealDecimalsAreNot() {
        for (String printed : new String[] {"31.00", "\"31,00\"", "31.0"}) {
            assertThat(read(json("lonnstrinn", printed)).fields().lonnstrinn()).as(printed).isEqualTo(31);
        }
        assertThat(read(json("lonnstrinn", "31.5")).fields().lonnstrinn()).isNull();
        assertThat(read(json("lonnstrinn", "\"4.1\"")).fields().lonnstrinn()).isNull();
    }

    @Test
    void zeroPercentIsAValidPositionPercentage() {
        assertThat(read(json("positionPercent", "0")).fields().positionPercent()).isZero();
    }

    @Test
    void aDateThatIsMalformedOrInTheFutureIsDropped() {
        assertThat(read(json("ansiennitetsdato", "\"2015-13\"")).fields().ansiennitetsdato()).isNull();
        assertThat(read(json("ansiennitetsdato", "\"01.08.2015\"")).fields().ansiennitetsdato()).isNull();
        assertThat(read(json("ansiennitetsdato", "\"" + YearMonth.now().plusMonths(1) + "\"")).fields()
                .ansiennitetsdato()).isNull();
        assertThat(read(json("ansiennitetsdato", "\"" + YearMonth.now() + "\"")).fields().ansiennitetsdato())
                .isEqualTo(YearMonth.now());
    }

    @Test
    void freeTextMustPassTheFormsWhitelistAndLengths() {
        PayslipReading reading = read(json("employerName", "\"<script>alert(1)</script>\"",
                "jobTitle", "\"" + "x".repeat(61) + "\""));

        assertThat(reading.fields().employerName()).isNull();
        assertThat(reading.fields().jobTitle()).isNull();
        assertThat(read(json("employerName", "\"Bærum kommune – Ås & Øvre (barnehage)\"")).fields().employerName())
                .isNull(); // the en dash is outside the whitelist
        assertThat(read(json("employerName", "\"Bærum kommune, Ås & Øvre (barnehage)\"")).fields().employerName())
                .isEqualTo("Bærum kommune, Ås & Øvre (barnehage)");
    }

    @Test
    void theAgreementMustBeOneTheApplicationKnows() {
        assertThat(read(json("tariffavtaleId", "\"made-up-agreement\"")).agreementId()).isNull();
        assertThat(read(json("tariffavtaleId", "\"unknown\"")).agreementId()).isNull();
        assertThat(read(json("tariffavtaleId", "7")).agreementId()).isNull();
        // the old agreement ids are not register ids
        assertThat(read(json("tariffavtaleId", "\"ks-hta\"")).agreementId()).isNull();
        assertThat(read(json("tariffavtaleId", "\"FUS-2024\"")).agreementId()).isEqualTo("fus");
        assertThat(read(json("tariffavtaleId", "\"STAT-2026\"")).agreementId()).isEqualTo("staten");
        assertThat(read(json("tariffavtaleId", "\"SPEKTER10-UNIO\"")).agreementId()).isEqualTo("spekter");
    }

    @Test
    void aRegisterRowForAPlaceholderAgreementGivesThatAgreementButNoJobCategory() {
        PayslipReading reading = read(json("tariffavtaleId", "\"NHO-481\"", "agreementConfidence", "\"high\"",
                "jobCategory", "\"nurse\""));

        assertThat(reading.agreementId()).isEqualTo("nho-helse-481");
        assertThat(reading.agreementConfidence()).isEqualTo(ConfidenceLevel.HIGH);
        assertThat(reading.jobCategory()).isNull();
    }

    @Test
    void theJobCategoryMustBelongToTheChosenAgreement() {
        assertThat(read(json("tariffavtaleId", "\"KS-2026\"", "jobCategory", "\"KS-05\"")).jobCategory()).isEqualTo("KS-05");
        // a lønnsgruppe of another agreement, or one the register does not offer, is dropped
        assertThat(read(json("tariffavtaleId", "\"PBL-2026\"", "jobCategory", "\"KS-05\"")).jobCategory()).isNull();
        assertThat(read(json("tariffavtaleId", "\"PBL-2026\"", "jobCategory", "\"PBL-6\"")).jobCategory()).isNull();
        assertThat(read(json("tariffavtaleId", "\"FUS-2024\"", "jobCategory", "\"KS-05\"")).jobCategory())
                .isNull();
        assertThat(read(json("tariffavtaleId", "\"unknown\"", "jobCategory", "\"KS-05\"")).jobCategory()).isNull();
        assertThat(read(json("tariffavtaleId", "\"KS-2026\"", "jobCategory", "42")).jobCategory()).isNull();
    }

    @Test
    void anUnknownConfidenceWordMeansLow() {
        assertThat(read(json("tariffavtaleId", "\"KS-2026\"", "agreementConfidence", "\"certain\"")).agreementConfidence())
                .isEqualTo(ConfidenceLevel.LOW);
        assertThat(read(json("tariffavtaleId", "\"KS-2026\"", "agreementConfidence", "\"medium\"")).agreementConfidence())
                .isEqualTo(ConfidenceLevel.MEDIUM);
    }

    @Test
    void aCodeFenceAroundTheJsonIsAccepted() {
        PayslipReading reading = read("```json\n" + json("lonnstrinn", "31") + "\n```");

        assertThat(reading.fields().lonnstrinn()).isEqualTo(31);
    }

    @Test
    void anAnswerThatIsNotAJsonObjectGivesNothing() {
        assertThat(read("Sorry, I cannot read this.").fields().foundCount()).isZero();
        assertThat(read("[1,2,3]").fields().foundCount()).isZero();
        assertThat(read(json("lonnstrinn", "31") + " and more").fields().foundCount()).isZero();
        assertThat(read(null).fields().foundCount()).isZero();
        assertThat(read("").fields().foundCount()).isZero();
    }

    @Test
    void aFailingModelCallGivesNothingAndNeverThrows() {
        when(api.model()).thenReturn("claude-sonnet-5-5");
        when(api.sendFile(anyString(), anyString(), anyString(), any(), anyInt()))
                .thenThrow(new LlmException("The AI service returned an error (HTTP 529)"));

        PayslipReading reading = new ChatPayslipFieldExtractor(api, new PromptBuilder(), agreements, register).extract(PDF);

        assertThat(reading.fields().foundCount()).isZero();
        assertThat(reading.agreementId()).isNull();
    }

    @Test
    void theStubFindsNothing() {
        assertThat(new StubPayslipFieldExtractor().extract(PDF).fields().foundCount()).isZero();
    }

    @Test
    void aPayslipWithOnlyEmployerPercentageAndYearlySalaryFillsThoseAndLeavesTheRestEmpty() {
        // A kindergarten payslip (SD Worx layout): no job title, job code, pay step or seniority date is printed.
        PayslipReading reading = read(json("employerName", "\"Læringsverkstedet Bjørndalen Barnehage AS\"",
                "jobTitle", "null", "annualSalaryFullTime", "422700.00", "positionPercent", "80.00",
                "ansiennitetsdato", "null", "lonnstrinn", "null", "stillingskode", "null",
                "tariffavtaleId", "\"unknown\"", "agreementConfidence", "\"low\"", "jobCategory", "null"));

        assertThat(reading.fields().employerName()).isEqualTo("Læringsverkstedet Bjørndalen Barnehage AS");
        assertThat(reading.fields().annualSalaryFullTime()).isEqualByComparingTo("422700");
        assertThat(reading.fields().positionPercent()).isEqualByComparingTo("80");
        assertThat(reading.fields().jobTitle()).isNull();
        assertThat(reading.fields().foundCount()).isEqualTo(3);
        assertThat(reading.salaryCalculated()).isFalse();
        assertThat(reading.agreementId()).isNull();
    }

    @Test
    void whenOnlyTheMonthlyAmountPaidAndThePercentageAreReadTheCodeWorksOutTheYearlySalary() {
        PayslipReading reading = read(json("annualSalaryFullTime", "null", "monthlySalaryPaid", "28180.00",
                "positionPercent", "80"));

        assertThat(reading.fields().annualSalaryFullTime()).isEqualByComparingTo("422700");
        assertThat(reading.salaryCalculated()).isTrue();
    }
}
