package com.tariffhelper.api;

import com.tariffhelper.llm.ChatApi;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The estimate with the seniority months assessed by the model against the agreement's rules (column O of the
 * tariff register). The model is mocked; the checks, the fallback and the pay lookup run for real.
 */
@SpringBootTest(properties = "app.rate-limit.per-client-per-minute=1000")
@AutoConfigureMockMvc
class SeniorityAssessmentIntegrationTest {

    // One public-service period of 144 months (2012-01 to 2023-12) in KS as a nurse.
    private static final String ESTIMATE = "{\"agreementId\":\"ks-hta\",\"jobCategory\":\"nurse\","
            + "\"experiences\":[{\"country\":\"NO\",\"kind\":\"public_service\","
            + "\"startDate\":\"2012-01\",\"endDate\":\"2023-12\"}]}";

    @Autowired
    MockMvc mvc;

    @MockitoBean
    ChatApi chat;

    private org.springframework.test.web.servlet.ResultActions estimate() throws Exception {
        return mvc.perform(post("/api/estimates").contentType(MediaType.APPLICATION_JSON).content(ESTIMATE));
    }

    @Test
    void theMonthsTheModelAssessesDecideTheSeniorityAndThePayStep() throws Exception {
        when(chat.model()).thenReturn("claude-sonnet-5-5");
        when(chat.send(anyString(), anyString(), anyInt())).thenReturn(
                "{\"periods\":[{\"index\":0,\"countedMonths\":60,\"possibleExtraMonths\":12,"
                        + "\"note\":\"Teller etter 12.1.1, men bare fem år er godkjent.\"}]}");

        estimate().andExpect(status().isOk())
                .andExpect(jsonPath("$.countedYears").value(5))
                .andExpect(jsonPath("$.countedYearsIfAllAccepted").value(6))
                .andExpect(jsonPath("$.enteredYears").value(12))
                .andExpect(jsonPath("$.perExperience[0].note").value("Teller etter 12.1.1, men bare fem år er godkjent."))
                .andExpect(jsonPath("$.caveats", hasItem(containsString("vurdert av en KI-modell"))));
    }

    @Test
    void anAnswerThatFailsTheChecksFallsBackToTheCodesCalculation() throws Exception {
        when(chat.model()).thenReturn("claude-sonnet-5-5");
        // 200 months for a period that is 144 months long
        when(chat.send(anyString(), anyString(), anyInt())).thenReturn(
                "{\"periods\":[{\"index\":0,\"countedMonths\":200,\"possibleExtraMonths\":0,\"note\":\"x y\"}]}");

        estimate().andExpect(status().isOk())
                .andExpect(jsonPath("$.countedYears").value(12))
                .andExpect(jsonPath("$.caveats", hasItem(containsString("Vi klarte ikke å få en KI-vurdering"))));
    }
}
