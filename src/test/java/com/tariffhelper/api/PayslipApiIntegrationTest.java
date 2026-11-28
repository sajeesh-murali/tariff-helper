package com.tariffhelper.api;

import com.tariffhelper.TestImages;
import com.tariffhelper.TestPdf;
import com.tariffhelper.domain.ConfidenceLevel;
import com.tariffhelper.domain.PayslipFields;
import com.tariffhelper.llm.PayslipFieldExtractor;
import com.tariffhelper.llm.PayslipFile;
import com.tariffhelper.llm.PayslipReading;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.YearMonth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** {@code POST /api/payslips/parse}. The payslip reader (the model call) is mocked, so no external calls are made. */
@SpringBootTest(properties = "app.rate-limit.per-client-per-minute=1000")
@AutoConfigureMockMvc
class PayslipApiIntegrationTest {

    private static final PayslipReading READING = new PayslipReading(
            new PayslipFields("7936", 45, YearMonth.of(2015, 8), "Oslo kommune", "Sykepleier", java.math.BigDecimal.valueOf(80),
                    BigDecimal.valueOf(612300)),
            false, "oslo-kommune", ConfidenceLevel.HIGH, "nurse");

    @Autowired
    MockMvc mvc;

    @MockitoBean
    PayslipFieldExtractor extractor;

    private ResultActions upload(byte[] bytes) throws Exception {
        return upload(bytes, "payslip.pdf", "application/pdf");
    }

    private ResultActions upload(byte[] bytes, String name, String contentType) throws Exception {
        return mvc.perform(multipart("/api/payslips/parse").file(new MockMultipartFile("file", name, contentType, bytes)));
    }

    @Test
    void theValuesTheModelReadAndTheAgreementItChoseAreReturnedForThePersonToCheck() throws Exception {
        when(extractor.extract(any())).thenReturn(READING);

        upload(TestPdf.samplePayslip())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.employerName").value("Oslo kommune"))
                .andExpect(jsonPath("$.jobTitle").value("Sykepleier"))
                .andExpect(jsonPath("$.positionPercent").value(80))
                .andExpect(jsonPath("$.annualSalaryFullTime").value(612300))
                .andExpect(jsonPath("$.currentAnnualSalary").value(489840))
                .andExpect(jsonPath("$.stillingskode").value("7936"))
                .andExpect(jsonPath("$.lonnstrinn").value(45))
                .andExpect(jsonPath("$.ansiennitetsdato").value("2015-08"))
                .andExpect(jsonPath("$.agreement.agreementId").value("oslo-kommune"))
                .andExpect(jsonPath("$.agreement.name").isNotEmpty())
                .andExpect(jsonPath("$.agreement.status").value("available"))
                .andExpect(jsonPath("$.agreement.source").value("ai"))
                .andExpect(jsonPath("$.agreement.confidence").value("high"))
                .andExpect(jsonPath("$.agreement.jobCategory").value("nurse"))
                .andExpect(jsonPath("$.fieldStatus.employerName").value("ai"))
                .andExpect(jsonPath("$.fieldStatus.annualSalaryFullTime").value("ai"))
                .andExpect(jsonPath("$.note").value(org.hamcrest.Matchers.containsString("Check them")));
    }

    @Test
    void anAgreementWithoutRulesIsSuggestedButFlaggedAsNotAvailable() throws Exception {
        when(extractor.extract(any())).thenReturn(new PayslipReading(READING.fields(), false, "staten",
                ConfidenceLevel.MEDIUM, null));

        upload(TestPdf.samplePayslip())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agreement.agreementId").value("staten"))
                .andExpect(jsonPath("$.agreement.status").value("placeholder"))
                .andExpect(jsonPath("$.agreement.unavailableReason").isNotEmpty());
    }

    @Test
    void aPayslipTheModelCouldNotReadGivesAnEmptyFormNotAnError() throws Exception {
        when(extractor.extract(any())).thenReturn(PayslipReading.empty());

        upload(TestPdf.samplePayslip())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.employerName").doesNotExist())
                .andExpect(jsonPath("$.agreement").doesNotExist())
                .andExpect(jsonPath("$.fieldStatus.employerName").value("notFound"));
    }

    @Test
    void thePdfIsSentToTheModelAsItIs() throws Exception {
        when(extractor.extract(any())).thenReturn(PayslipReading.empty());
        byte[] pdf = TestPdf.samplePayslip();

        upload(pdf).andExpect(status().isOk());

        ArgumentCaptor<PayslipFile> sent = ArgumentCaptor.forClass(PayslipFile.class);
        verify(extractor).extract(sent.capture());
        assertThat(sent.getValue().mediaType()).isEqualTo("application/pdf");
        assertThat(sent.getValue().bytes()).isEqualTo(pdf);
    }

    @Test
    void aPictureIsSentToTheModelAsAJpegWhateverItsNameOrDeclaredType() throws Exception {
        when(extractor.extract(any())).thenReturn(PayslipReading.empty());

        upload(TestImages.png(300, 200), "payslip.pdf", "application/pdf").andExpect(status().isOk());

        ArgumentCaptor<PayslipFile> sent = ArgumentCaptor.forClass(PayslipFile.class);
        verify(extractor).extract(sent.capture());
        assertThat(sent.getValue().mediaType()).isEqualTo("image/jpeg");
    }

    @Test
    void aFileThatIsNeitherAPdfNorAPictureIsRejectedWithoutEchoingItAndNothingReachesTheModel() throws Exception {
        upload("SECRET text, not a payslip".getBytes(StandardCharsets.UTF_8), "x.pdf", "application/pdf")
                .andExpect(status().isBadRequest())
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("SECRET"))));

        verify(extractor, never()).extract(any());
    }

    @Test
    void aProtectedPdfAsksForThePasswordAndNothingReachesTheModel() throws Exception {
        byte[] protectedPdf = TestPdf.withPassword(TestPdf.samplePayslip(), "hemmelig");

        upload(protectedPdf)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("password protected")));

        verify(extractor, never()).extract(any());
    }

    @Test
    void aProtectedPdfIsOpenedWhenThePasswordIsSentAndTheModelGetsItWithoutProtection() throws Exception {
        when(extractor.extract(any())).thenReturn(READING);
        byte[] protectedPdf = TestPdf.withPassword(TestPdf.samplePayslip(), "hemmelig");

        mvc.perform(multipart("/api/payslips/parse")
                        .file(new MockMultipartFile("file", "payslip.pdf", "application/pdf", protectedPdf))
                        .param("password", "hemmelig"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.employerName").value("Oslo kommune"));

        ArgumentCaptor<PayslipFile> sent = ArgumentCaptor.forClass(PayslipFile.class);
        verify(extractor).extract(sent.capture());
        try (var document = org.apache.pdfbox.Loader.loadPDF(sent.getValue().bytes())) {
            assertThat(document.isEncrypted()).isFalse();
        }
    }

    @Test
    void aWrongPasswordIsRejectedAndNeverEchoed() throws Exception {
        byte[] protectedPdf = TestPdf.withPassword(TestPdf.samplePayslip(), "hemmelig");

        mvc.perform(multipart("/api/payslips/parse")
                        .file(new MockMultipartFile("file", "payslip.pdf", "application/pdf", protectedPdf))
                        .param("password", "feil-passord"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("The password is wrong."))
                .andExpect(content().string(
                        org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("feil-passord"))));

        verify(extractor, never()).extract(any());
    }

    @Test
    void aTooLongPasswordIsRejected() throws Exception {
        mvc.perform(multipart("/api/payslips/parse")
                        .file(new MockMultipartFile("file", "payslip.pdf", "application/pdf", TestPdf.samplePayslip()))
                        .param("password", "x".repeat(PayslipController.MAX_PASSWORD_CHARS + 1)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void aPdfOverTwoMegabytesIsRejected() throws Exception {
        byte[] bigPdf = new byte[(int) PayslipController.MAX_PDF_BYTES + 1];
        System.arraycopy("%PDF-1.7".getBytes(StandardCharsets.US_ASCII), 0, bigPdf, 0, 8);

        upload(bigPdf).andExpect(status().isPayloadTooLarge());

        verify(extractor, never()).extract(any());
    }

    @Test
    void aPictureOverEightMegabytesIsRejected() throws Exception {
        upload(new byte[(int) PayslipController.MAX_IMAGE_BYTES + 1], "photo.jpg", "image/jpeg")
                .andExpect(status().isPayloadTooLarge());

        verify(extractor, never()).extract(any());
    }

    @Test
    void aMissingFileIsABadRequest() throws Exception {
        mvc.perform(multipart("/api/payslips/parse")).andExpect(status().isBadRequest());
    }
}
