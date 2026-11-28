package com.tariffhelper.llm;

/**
 * A payslip ready to be read by the model: a PDF or a picture the model accepts. Held in memory only.
 *
 * @param mediaType application/pdf, image/jpeg or image/png
 */
public record PayslipFile(String mediaType, byte[] bytes) {
}
