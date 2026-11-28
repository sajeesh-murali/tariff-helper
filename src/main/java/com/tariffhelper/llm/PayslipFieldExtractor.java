package com.tariffhelper.llm;

/** Reads the form values out of an uploaded payslip. Never throws; anything unusable is left null. */
public interface PayslipFieldExtractor {

    PayslipReading extract(PayslipFile payslip);
}
