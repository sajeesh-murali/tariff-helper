package com.tariffhelper.ocr;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings for turning HEIC/HEIF pictures (the iPhone format) into PNG, bound from {@code app.ocr}. The prefix is kept
 * from the time pictures were read with OCR on this server; the model now reads the picture.
 *
 * @param enabled        false turns HEIC/HEIF conversion off (a clear message is shown instead)
 * @param heicCommand    the ImageMagick program (with HEIF support) that turns HEIC/HEIF pictures into PNG
 * @param timeoutSeconds how long one conversion may take
 * @param maxSide        the longest side, in pixels, a converted picture is scaled to
 */
@ConfigurationProperties(prefix = "app.ocr")
public record OcrProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("magick") String heicCommand,
        @DefaultValue("90") int timeoutSeconds,
        @DefaultValue("3000") int maxSide) {
}
