package com.tariffhelper.service;

import com.tariffhelper.api.ApiExceptions.InvalidRequestException;
import com.tariffhelper.llm.PayslipFile;
import com.tariffhelper.ocr.HeicConverter;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;

/**
 * Gets an uploaded payslip ready for the model, in memory only. The kind of file is decided from its first bytes, not
 * its name. The model reads PDF, JPEG and PNG, so:
 * a PDF is sent as it is, except that a password-protected one is opened with the person's password and saved
 * without protection (the model cannot open a protected file, and the password is never sent on);
 * a picture is turned the right way up (phone photos often only note the turn in the EXIF data), scaled down when it
 * is large, and sent as a JPEG; TIFF is converted the same way and HEIC/HEIF first becomes a PNG on this server.
 *
 * Privacy: error messages never contain anything from the file or the password.
 */
@Component
public class PayslipFilePreparer {

    static final int MAX_PAGES = 5;
    static final String PASSWORD_REQUIRED = "The PDF is password protected. Send the password in the 'password' field.";
    static final String PASSWORD_WRONG = "The password is wrong.";
    static final String UNSUPPORTED = "The file must be a PDF, JPG, PNG, WebP, TIFF, HEIC or HEIF.";
    /** Refuses pictures that would need too much memory to decode. */
    static final long MAX_PIXELS = 25_000_000L;
    /** The model scales pictures larger than about 1600 px down itself, so more would only cost time. */
    static final int MAX_SIDE = 2000;

    private final HeicConverter heic;

    public PayslipFilePreparer(HeicConverter heic) {
        this.heic = heic;
    }

    /** @param password for a password-protected PDF; null otherwise. Ignored for pictures. Never logged. */
    public PayslipFile prepare(byte[] file, String password) {
        PayslipFileType type = PayslipFileType.detect(file);
        return switch (type) {
            case PDF -> pdf(file, password);
            case PNG, JPEG, WEBP, TIFF -> picture(file, type);
            case HEIC -> picture(heic.toPng(file), PayslipFileType.PNG);
            case UNKNOWN -> throw new InvalidRequestException(UNSUPPORTED);
        };
    }

    private static PayslipFile pdf(byte[] bytes, String password) {
        try (PDDocument document = Loader.loadPDF(bytes, password == null ? "" : password)) {
            if (document.getNumberOfPages() > MAX_PAGES) {
                throw new InvalidRequestException("The PDF has too many pages for a payslip (at most "
                        + MAX_PAGES + ").");
            }
            if (!document.isEncrypted()) {
                return new PayslipFile("application/pdf", bytes);
            }
            document.setAllSecurityToBeRemoved(true);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            document.save(out);
            return new PayslipFile("application/pdf", out.toByteArray());
        } catch (InvalidPasswordException e) {
            throw new InvalidRequestException(password == null || password.isEmpty() ? PASSWORD_REQUIRED : PASSWORD_WRONG);
        } catch (IOException e) {
            throw new InvalidRequestException("The PDF could not be read.");
        }
    }

    private static PayslipFile picture(byte[] bytes, PayslipFileType type) {
        BufferedImage image = decode(bytes);
        if (type == PayslipFileType.JPEG) {
            image = rotateUpright(image, exifOrientation(bytes));
        }
        return new PayslipFile("image/jpeg", toJpeg(scaleDown(image)));
    }

    /** Scales to at most {@link #MAX_SIDE} on the longest side. Smaller pictures are left as they are. */
    static BufferedImage scaleDown(BufferedImage source) {
        int longest = Math.max(source.getWidth(), source.getHeight());
        if (longest <= MAX_SIDE) {
            return source;
        }
        double factor = (double) MAX_SIDE / longest;
        int width = Math.max(1, (int) Math.round(source.getWidth() * factor));
        int height = Math.max(1, (int) Math.round(source.getHeight() * factor));
        BufferedImage scaled = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = scaled.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, width, height);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(source, 0, 0, width, height, null);
        } finally {
            g.dispose();
        }
        return scaled;
    }

    /** A JPEG on a white background (a transparent picture would otherwise turn black). */
    private static byte[] toJpeg(BufferedImage image) {
        BufferedImage rgb = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, rgb.getWidth(), rgb.getHeight());
            g.drawImage(image, 0, 0, null);
        } finally {
            g.dispose();
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!ImageIO.write(rgb, "jpg", out)) {
                throw new IOException("no JPEG writer");
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new InvalidRequestException("The picture could not be read.");
        }
    }

    private static BufferedImage decode(byte[] file) {
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(file))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                throw new InvalidRequestException("The picture could not be read.");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(in);
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels > MAX_PIXELS) {
                    throw new InvalidRequestException("The picture is too large. Use a smaller picture.");
                }
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException e) {
            if (e instanceof InvalidRequestException invalid) {
                throw invalid;
            }
            throw new InvalidRequestException("The picture could not be read.");
        }
    }


    /** Phone cameras often store the picture sideways and only note the turn in the EXIF data. */
    static BufferedImage rotateUpright(BufferedImage image, int orientation) {
        int degrees = switch (orientation) {
            case 3 -> 180;
            case 6 -> 90;
            case 8 -> 270;
            default -> 0;
        };
        if (degrees == 0) {
            return image;
        }
        int w = image.getWidth();
        int h = image.getHeight();
        boolean sideways = degrees != 180;
        BufferedImage turned = new BufferedImage(sideways ? h : w, sideways ? w : h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = turned.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, turned.getWidth(), turned.getHeight());
            AffineTransform t = new AffineTransform();
            t.translate(turned.getWidth() / 2.0, turned.getHeight() / 2.0);
            t.rotate(Math.toRadians(degrees));
            t.translate(-w / 2.0, -h / 2.0);
            g.drawImage(image, t, null);
        } finally {
            g.dispose();
        }
        return turned;
    }

    /** The EXIF orientation of a JPEG (1 = as is), or 1 when it is missing or cannot be read. */
    static int exifOrientation(byte[] jpeg) {
        int i = 2;
        while (i + 4 <= jpeg.length && (jpeg[i] & 0xFF) == 0xFF) {
            int marker = jpeg[i + 1] & 0xFF;
            if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                i += 2;
                continue;
            }
            if (marker == 0xDA || marker == 0xD9) {
                break;
            }
            int length = ((jpeg[i + 2] & 0xFF) << 8) | (jpeg[i + 3] & 0xFF);
            if (marker == 0xE1 && length >= 8 && i + 10 <= jpeg.length
                    && jpeg[i + 4] == 'E' && jpeg[i + 5] == 'x' && jpeg[i + 6] == 'i' && jpeg[i + 7] == 'f'
                    && jpeg[i + 8] == 0 && jpeg[i + 9] == 0) {
                return orientationFromTiff(jpeg, i + 10, Math.min(jpeg.length, i + 2 + length));
            }
            i += 2 + length;
        }
        return 1;
    }

    private static int orientationFromTiff(byte[] b, int tiff, int end) {
        if (tiff + 8 > end) {
            return 1;
        }
        boolean little = b[tiff] == 'I' && b[tiff + 1] == 'I';
        if (!little && !(b[tiff] == 'M' && b[tiff + 1] == 'M')) {
            return 1;
        }
        long ifd = u32(b, tiff + 4, little);
        long entriesAt = tiff + ifd;
        if (ifd < 8 || entriesAt + 2 > end) {
            return 1;
        }
        int count = u16(b, (int) entriesAt, little);
        for (int n = 0; n < count; n++) {
            long entry = entriesAt + 2 + 12L * n;
            if (entry + 12 > end) {
                return 1;
            }
            if (u16(b, (int) entry, little) == 0x0112) {
                int value = u16(b, (int) entry + 8, little);
                return value >= 1 && value <= 8 ? value : 1;
            }
        }
        return 1;
    }

    private static int u16(byte[] b, int at, boolean little) {
        int first = b[at] & 0xFF;
        int second = b[at + 1] & 0xFF;
        return little ? (second << 8) | first : (first << 8) | second;
    }

    private static long u32(byte[] b, int at, boolean little) {
        long first = u16(b, at, little);
        long second = u16(b, at + 2, little);
        return little ? (second << 16) | first : (first << 16) | second;
    }
}
