package com.tariffhelper.api.dto.response;

import com.tariffhelper.domain.Agreement;

import java.util.List;

/**
 * What the form needs to know about an agreement. Internal rules and pay tables are not exposed.
 * usesLonnsgrupper: the categories are lønnsgrupper (shown as radio buttons), not job types (a list).
 */
public record AgreementSummary(
        String id,
        String name,
        String sector,
        String status,
        String unavailableReason,
        boolean usesLonnsgrupper,
        List<JobCategoryOption> jobCategories) {

    /** examples: example occupations to show in small grey text under the option, or null. */
    public record JobCategoryOption(String id, String label, String examples) {
    }

    public static AgreementSummary from(Agreement agreement) {
        List<JobCategoryOption> options = agreement.jobCategories().stream()
                .map(c -> new JobCategoryOption(c.id(), c.label(), c.examples()))
                .toList();
        return new AgreementSummary(agreement.id(), agreement.name(), agreement.sector(),
                agreement.status(), agreement.unavailableReason(), agreement.usesLonnsgrupper(), options);
    }
}
