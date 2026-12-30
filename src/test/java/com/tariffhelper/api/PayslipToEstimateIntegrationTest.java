package com.tariffhelper.api;

import com.jayway.jsonpath.JsonPath;
import com.tariffhelper.domain.ConfidenceLevel;
import com.tariffhelper.domain.PayslipFields;
import com.tariffhelper.llm.ChatApi;
import com.tariffhelper.llm.PayslipFieldExtractor;
import com.tariffhelper.llm.PayslipReading;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.YearMonth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The whole path a person takes: upload {@code payslips/sample-payslip.pdf} to {@code POST /api/payslips/parse}, then
 * send the values it returned to {@code POST /api/estimates}. Everything runs for real (file preparation, agreement
 * lookup, seniority, pay lookup) except the model: the payslip reader is replaced by what the model would have
 * returned, so no external model is called. The PDF holds invented data.
 */
@SpringBootTest(properties = "app.rate-limit.per-client-per-minute=1000")
@AutoConfigureMockMvc
class PayslipToEstimateIntegrationTest {

    /** What the model would read from the sample PDF, after the code checked every value. */
    private static final PayslipReading SAMPLE_READING = new PayslipReading(
            new PayslipFields("58", 26, YearMonth.of(2023, 8), "Oslo kommune", "Sykepleier", java.math.BigDecimal.valueOf(100),
                    BigDecimal.valueOf(576000)),
            false, "oslo-kommune", ConfidenceLevel.HIGH, "nurse");

    @Autowired
    MockMvc mvc;

    @MockitoBean
    ChatApi chat;

    @MockitoBean
    PayslipFieldExtractor extractor;

    private static byte[] samplePdf() throws IOException {
        try (InputStream in = new ClassPathResource("payslips/sample-payslip.pdf").getInputStream()) {
            return in.readAllBytes();
        }
    }

    private String parseSamplePayslip() throws Exception {
        return mvc.perform(multipart("/api/payslips/parse")
                        .file(new MockMultipartFile("file", "payslip.pdf", "application/pdf", samplePdf())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    @Test
    void thePayslipIsReadAndItsValuesFeedTheEstimate() throws Exception {
        when(extractor.extract(any())).thenReturn(SAMPLE_READING);

        // Step 1: upload the payslip
        String parsed = parseSamplePayslip();

        assertThat(JsonPath.<String>read(parsed, "$.employerName")).isEqualTo("Oslo kommune");
        assertThat(JsonPath.<Integer>read(parsed, "$.positionPercent")).isEqualTo(100);
        assertThat(JsonPath.<Integer>read(parsed, "$.currentAnnualSalary")).isEqualTo(576000);
        assertThat(JsonPath.<String>read(parsed, "$.agreement.agreementId")).isEqualTo("oslo-kommune");
        assertThat(JsonPath.<String>read(parsed, "$.agreement.source")).isEqualTo("ai");
        assertThat(JsonPath.<String>read(parsed, "$.agreement.status")).isEqualTo("available");
        assertThat(JsonPath.<String>read(parsed, "$.agreement.jobCategory")).isEqualTo("nurse");

        assertThat(JsonPath.<String>read(parsed, "$.fieldStatus.annualSalaryFullTime")).isEqualTo("ai");

        // Step 2: the page sends the checked values, plus the work history, to the estimate
        String estimate = "{\"agreementId\":\"" + JsonPath.read(parsed, "$.agreement.agreementId") + "\","
                + "\"jobCategory\":\"" + JsonPath.read(parsed, "$.agreement.jobCategory") + "\","
                + "\"employerName\":\"" + JsonPath.read(parsed, "$.employerName") + "\","
                + "\"jobTitle\":\"" + JsonPath.read(parsed, "$.jobTitle") + "\","
                + "\"positionPercent\":" + JsonPath.read(parsed, "$.positionPercent") + ","
                + "\"currentAnnualSalary\":" + JsonPath.read(parsed, "$.currentAnnualSalary") + ","
                + "\"stillingskode\":\"" + JsonPath.read(parsed, "$.stillingskode") + "\","
                + "\"lonnstrinn\":" + JsonPath.read(parsed, "$.lonnstrinn") + ","
                + "\"ansiennitetsdato\":\"" + JsonPath.read(parsed, "$.ansiennitetsdato") + "\","
                + "\"experiences\":[{\"country\":\"NO\",\"kind\":\"public_service\","
                + "\"startDate\":\"2012-01\",\"endDate\":\"2023-12\"}]}";

        mvc.perform(post("/api/estimates").contentType(MediaType.APPLICATION_JSON).content(estimate))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.countedYears").value(12))
                // Oslo nurse (ramme 2601) at 12 completed years: 614600 (see oslo-kommune.yaml)
                .andExpect(jsonPath("$.estimatedMinimumSalary.min").value(614600))
                .andExpect(jsonPath("$.estimatedMinimumSalary.max").value(614600))
                .andExpect(jsonPath("$.differenceFromCurrent.min").value(38600))
                .andExpect(jsonPath("$.agreementSuggestion").doesNotExist())
                // Step 26 on the ladder is 3 years: the employer credits 9 years fewer than the rules count.
                .andExpect(jsonPath("$.creditedVsCounted.basis").value("lonnstrinn"))
                .andExpect(jsonPath("$.creditedVsCounted.creditedYears").value(3))
                .andExpect(jsonPath("$.creditedVsCounted.countedYears").value(12))
                .andExpect(jsonPath("$.confidence.level").value("medium"))
                .andExpect(jsonPath("$.explanation").doesNotExist());

        // The only model call of the estimate is the seniority assessment of the work history. The mocked model gives
        // no answer, so the code's own calculation (checked above) is used. Pay and the person's values stay out of it.
        org.mockito.ArgumentCaptor<String> prompt = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(chat, org.mockito.Mockito.times(1)).send(anyString(), prompt.capture(), anyInt());
        assertThat(prompt.getValue()).contains("kind=PUBLIC_SERVICE").contains("from=2012-01")
                .doesNotContain("576000").doesNotContain("614600").doesNotContain("lonnstrinn");
    }

    @Test
    void ifTheModelFindsNothingThePersonStillGetsAnAnswerAndCanTypeTheValuesIn() throws Exception {
        when(extractor.extract(any())).thenReturn(PayslipReading.empty());

        mvc.perform(multipart("/api/payslips/parse")
                        .file(new MockMultipartFile("file", "payslip.pdf", "application/pdf", samplePdf())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.employerName").doesNotExist())
                .andExpect(jsonPath("$.agreement").doesNotExist())
                .andExpect(jsonPath("$.fieldStatus.employerName").value("notFound"))
                .andExpect(content().string(not(containsString("Kari"))));
    }

    @Test
    void theEstimateWorksFromTypedValuesWithoutAnyPayslip() throws Exception {
        mvc.perform(post("/api/estimates").contentType(MediaType.APPLICATION_JSON).content(
                        "{\"employerName\":\"Bydel Grünerløkka\",\"jobTitle\":\"sykepleier\",\"positionPercent\":100,"
                                + "\"currentAnnualSalary\":576000,\"experiences\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agreementSuggestion.agreementId").value("oslo-kommune"))
                .andExpect(jsonPath("$.agreementSuggestion.assumed").value(true))
                .andExpect(jsonPath("$.confidence.level").value("medium"));

        // The rules decided the agreement and the estimate needs no explanation, so no model call at all.
        verify(chat, never()).send(anyString(), anyString(), anyInt());
    }
}
