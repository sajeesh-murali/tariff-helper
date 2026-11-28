package com.tariffhelper.llm;

/** Used with LLM_PROVIDER=stub (and for providers that cannot read files): finds nothing, so the person types the values in. */
public class StubPayslipFieldExtractor implements PayslipFieldExtractor {

    @Override
    public PayslipReading extract(PayslipFile payslip) {
        return PayslipReading.empty();
    }
}
