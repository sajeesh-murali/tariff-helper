package com.tariffhelper.service;

import com.tariffhelper.TestImages;
import com.tariffhelper.TestPdf;
import com.tariffhelper.api.ApiExceptions.InvalidRequestException;
import com.tariffhelper.llm.PayslipFile;
import com.tariffhelper.ocr.HeicConverter;
import org.apache.pdfbox.Loader;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What the model is sent: a PDF as it is (opened if protected), a picture as an upright, not-too-large JPEG. */
class PayslipFilePreparerTest {

    private final HeicConverter heic = mock(HeicConverter.class);
    private final PayslipFilePreparer preparer = new PayslipFilePreparer(heic);

    private static BufferedImage image(PayslipFile file) throws IOException {
        assertThat(file.mediaType()).isEqualTo("image/jpeg");
        return ImageIO.read(new ByteArrayInputStream(file.bytes()));
    }

    @Test
    void aPdfIsSentAsItIs() {
        byte[] pdf = TestPdf.samplePayslip();

        PayslipFile file = preparer.prepare(pdf, null);

        assertThat(file.mediaType()).isEqualTo("application/pdf");
        assertThat(file.bytes()).isEqualTo(pdf);
    }

    @Test
    void aProtectedPdfIsOpenedWithThePasswordAndSentWithoutProtection() throws IOException {
        byte[] protectedPdf = TestPdf.withPassword(TestPdf.samplePayslip(), "hemmelig");

        PayslipFile file = preparer.prepare(protectedPdf, "hemmelig");

        assertThat(file.mediaType()).isEqualTo("application/pdf");
        try (var document = Loader.loadPDF(file.bytes())) { // no password needed any more
            assertThat(document.isEncrypted()).isFalse();
            assertThat(document.getNumberOfPages()).isEqualTo(1);
        }
    }

    @Test
    void aProtectedPdfWithoutOrWithAWrongPasswordIsRefusedWithoutEchoingThePassword() {
        byte[] protectedPdf = TestPdf.withPassword(TestPdf.samplePayslip(), "hemmelig");

        assertThatThrownBy(() -> preparer.prepare(protectedPdf, null))
                .isInstanceOf(InvalidRequestException.class).hasMessage(PayslipFilePreparer.PASSWORD_REQUIRED);
        assertThatThrownBy(() -> preparer.prepare(protectedPdf, ""))
                .isInstanceOf(InvalidRequestException.class).hasMessage(PayslipFilePreparer.PASSWORD_REQUIRED);
        assertThatThrownBy(() -> preparer.prepare(protectedPdf, "feil-passord"))
                .isInstanceOf(InvalidRequestException.class).hasMessage(PayslipFilePreparer.PASSWORD_WRONG);
    }

    @Test
    void aPdfWithTooManyPagesIsRefused() {
        byte[] pdf = TestPdf.pages(PayslipFilePreparer.MAX_PAGES + 1, List.of("Lønnsslipp"));

        assertThatThrownBy(() -> preparer.prepare(pdf, null))
                .isInstanceOf(InvalidRequestException.class).hasMessageContaining("too many pages");
    }

    @Test
    void aBrokenPdfIsRefusedWithoutEchoingIt() {
        byte[] broken = "%PDF-1.4 this is not really a pdf SECRET".getBytes(StandardCharsets.US_ASCII);

        assertThatThrownBy(() -> preparer.prepare(broken, null))
                .isInstanceOf(InvalidRequestException.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("SECRET"));
    }

    @Test
    void aPictureBecomesAJpegAndSmallOnesAreNotEnlarged() throws IOException {
        for (byte[] picture : List.of(TestImages.png(300, 200), TestImages.jpeg(300, 200), TestImages.tiff(300, 200),
                TestImages.webp())) {
            BufferedImage result = image(preparer.prepare(picture, null));
            assertThat(Math.max(result.getWidth(), result.getHeight())).isLessThanOrEqualTo(300);
        }
        assertThat(image(preparer.prepare(TestImages.png(300, 200), null)).getWidth()).isEqualTo(300);
    }

    @Test
    void aLargePictureIsScaledDownToTheLimitKeepingItsShape() throws IOException {
        BufferedImage result = image(preparer.prepare(TestImages.jpeg(4000, 3000), null));

        assertThat(result.getWidth()).isEqualTo(PayslipFilePreparer.MAX_SIDE);
        assertThat(result.getHeight()).isEqualTo(1500);
    }

    @Test
    void aPhotoStoredSidewaysIsTurnedUpright() throws IOException {
        // EXIF orientation 6: the picture must be turned a quarter, so a wide picture becomes a tall one.
        BufferedImage result = image(preparer.prepare(TestImages.jpegWithOrientation(400, 200, 6), null));

        assertThat(result.getWidth()).isEqualTo(200);
        assertThat(result.getHeight()).isEqualTo(400);
    }

    @Test
    void aHeicPictureIsConvertedOnTheServerFirst() throws IOException {
        byte[] heicFile = TestImages.heicHeader("heic");
        when(heic.toPng(heicFile)).thenReturn(TestImages.png(120, 80));

        BufferedImage result = image(preparer.prepare(heicFile, null));

        assertThat(result.getWidth()).isEqualTo(120);
        verify(heic).toPng(heicFile);
    }

    @Test
    void theKindOfFileComesFromItsBytesNotItsName() {
        assertThatThrownBy(() -> preparer.prepare("just some text, not a payslip".getBytes(StandardCharsets.UTF_8), null))
                .isInstanceOf(InvalidRequestException.class).hasMessage(PayslipFilePreparer.UNSUPPORTED);
    }

    @Test
    void aPictureThatCannotBeDecodedIsRefusedWithoutEchoingIt() {
        byte[] corrupt = TestImages.png(100, 100);
        for (int i = 40; i < corrupt.length; i++) {
            corrupt[i] = 0;
        }

        assertThatThrownBy(() -> preparer.prepare(corrupt, null)).isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void aPictureWithTooManyPixelsIsRefusedBeforeItIsDecoded() {
        // 6000 x 5000 = 30 million pixels, above the 25 million limit
        assertThatThrownBy(() -> preparer.prepare(TestImages.png(6000, 5000), null))
                .isInstanceOf(InvalidRequestException.class).hasMessageContaining("too large");
    }
}
