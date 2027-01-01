package com.tariffhelper.domain;

/**
 * A job the user can pick on the form. For agreements in the tariff register this is a lønnsgruppe (salary group),
 * loaded from the sheet "Lønnsgrupper"; for the others (Oslo kommune) it is a job type from the agreement file.
 *
 * @param educationRequired whether the position has a specific education requirement.
 *                          This decides how private service and home work are credited.
 * @param salaryGroup       key into the agreement's salaryLadders
 * @param note              optional assumption to show the user (for example an unconfirmed mapping)
 * @param examples          example occupations, shown in small grey text under the option (register: "Eksempler"); or null
 * @param distinction       what separates this group from the others, help for the model that suggests a group; never
 *                          shown to the user and never a source for pay; or null
 */
public record JobCategory(
        String id,
        String label,
        Boolean educationRequired,
        String salaryGroup,
        String note,
        String examples,
        String distinction) {

    /** A job category without examples or distinguishing text. */
    public JobCategory(String id, String label, Boolean educationRequired, String salaryGroup, String note) {
        this(id, label, educationRequired, salaryGroup, note, null, null);
    }

    public boolean requiresEducation() {
        return Boolean.TRUE.equals(educationRequired);
    }
}
