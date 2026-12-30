package com.tariffhelper.llm;

import com.tariffhelper.api.dto.request.ExperienceDto;
import com.tariffhelper.domain.JobCategory;
import com.tariffhelper.domain.SeniorityResult;

import java.util.List;
import java.util.Optional;

/**
 * Assesses the dated work history against the seniority rules of the chosen agreement (column O of the tariff
 * register) with a model. The answer is checked in code before it is used; when there is no usable answer the caller
 * uses the code's own calculation.
 */
public interface SeniorityAdvisor {

    /** False for the stub: no model is asked, so there is no model assessment to mention to the person. */
    default boolean active() {
        return true;
    }

    /**
     * @param baseline the code's own result for the same history. The model is not shown its figures; it supplies the
     *                 months each period was entered for, the labels, and the limits the answer is checked against.
     * @return the assessed result, or empty when the model gave no usable answer
     */
    Optional<SeniorityResult> assess(String agreementName, String rules, JobCategory job,
                                     List<ExperienceDto> experiences, SeniorityResult baseline);
}
