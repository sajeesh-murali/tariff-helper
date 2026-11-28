package com.tariffhelper.llm;

import com.tariffhelper.domain.ConfidenceLevel;
import com.tariffhelper.domain.PayslipFields;

/**
 * What the model read from a payslip, after every value was checked.
 *
 * @param salaryCalculated true when the yearly salary was worked out in code from a monthly salary on the payslip
 * @param agreementId      the agreement the model chose, checked against the list of agreements; null when none
 * @param jobCategory      the job category of that agreement, checked against its list; null when none
 */
public record PayslipReading(PayslipFields fields, boolean salaryCalculated, String agreementId,
                             ConfidenceLevel agreementConfidence, String jobCategory) {

    public static PayslipReading empty() {
        return new PayslipReading(PayslipFields.empty(), false, null, ConfidenceLevel.UNKNOWN, null);
    }
}
