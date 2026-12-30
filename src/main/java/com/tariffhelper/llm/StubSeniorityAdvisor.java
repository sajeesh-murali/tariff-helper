package com.tariffhelper.llm;

import com.tariffhelper.api.dto.request.ExperienceDto;
import com.tariffhelper.domain.JobCategory;
import com.tariffhelper.domain.SeniorityResult;

import java.util.List;
import java.util.Optional;

/** Used when no real LLM is configured. Makes no external calls; the code's own calculation is used. */
public class StubSeniorityAdvisor implements SeniorityAdvisor {

    @Override
    public boolean active() {
        return false;
    }

    @Override
    public Optional<SeniorityResult> assess(String agreementName, String rules, JobCategory job,
                                            List<ExperienceDto> experiences, SeniorityResult baseline) {
        return Optional.empty();
    }
}
