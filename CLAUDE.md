# Tariff Helper

Spring Boot 3.5 / Java 21 / Maven, single module. Pilot app that helps people in Norwegian public-sector jobs
(mostly migrants) check whether previous work experience should give higher seniority and pay under their
collective agreement. Output is in Norwegian (bokmål). Read README.md for the current behaviour.

## Commands
- Build and test everything: `mvn clean verify` (must pass before you finish any task)
- Run locally: `mvn spring-boot:run` (Claude Sonnet 5.5 via Anthropic by default; needs `ANTHROPIC_API_KEY`)
- Run with no external calls: set `LLM_PROVIDER=stub`. Other values: `openai` (needs `OPENAI_API_KEY`),
  `openrouter` (needs `OPENROUTER_API_KEY`) and `anthropic` (the default; needs `ANTHROPIC_API_KEY`). Only `anthropic`,
  and `openrouter` with a Claude model, can read payslips; other providers leave the form empty. Keys come from the environment, never from YAML.

## Rules that must not be broken
1. **The code calculates pay; the LLM may assess seniority months.** Pay steps, salaries, differences and confidence levels
   are computed in Java from the YAML files. Never let an LLM produce or change a salary figure. **One exception, decided
   by the owner:** the months of seniority for the dated work history are assessed by the LLM against the agreement's
   seniority rules (column O of `register/tariff-avtaler.json`), then checked in code (`ChatSeniorityAdvisor`); on no
   usable answer the code's `SeniorityCalculator` is used.
2. **Agreement rules and pay tables live in `src/main/resources/agreements/*.yaml`.** Each has source comments.
   Do not change a rule or number without a source; ask the user first. `AgreementRepositoryTest` checks the pay tables.
3. **Privacy.** Nothing is stored, **except** (owner decision, business requirement) one anonymous line per successful estimate in `data/suggestion-feedback.jsonl` (`SuggestionFeedbackLog`): time, the AI's suggested tariffavtale and lønnsgruppe and the person's final ones, as ids only, so the accuracy of the suggestions can be followed. Nothing else, and nothing that links lines to one person. The privacy page says so. Never log request or response bodies, prompts or model answers. Error messages must
   not echo submitted values. Send the LLM the minimum data needed. **One exception, decided by the owner:** an
   uploaded payslip (PDF or picture) is sent whole and unredacted to Claude Sonnet, either through OpenRouter
   (restricted to Anthropic as host) or directly to the Anthropic API, so it can be read
   (a picture cannot be redacted first). It is held in memory only, never stored or logged, and nothing else about the
   person goes to the LLM, **except** (owner decision) the dated work history for the seniority assessment: kind,
   country, relevance, workType and start/end month per period, no employer names, no pay. The privacy page and FAQ say so; keep them in step with this.
4. **Prompt-injection safety.** Free text from the user (employer, job title, workType) is restricted by character
   whitelist and length, and placed inside `<user_data>` tags that the system prompt says are data, never instructions.
   Anything the LLM returns must be validated against an allowlist before use. Text on an uploaded payslip is data
   too: the payslip prompt says so, and every value Claude returns (numbers in range, free text through the
   whitelist, agreement and job category from the agreement files) is checked in code before it reaches the form.
5. Keep the stub LLM working so tests never call a real model. `src/test/resources/config/application.yml` sets
   `app.llm.provider: stub`; keep it that way. A test that needs a real client must use MockRestServiceServer.
6. Add or update tests for every behaviour change (JUnit 5, AssertJ, MockMvc, MockRestServiceServer).

## Layout
`api` (controllers, DTOs, exception handler), `domain`, `service` (SeniorityCalculator, SalaryEstimator, EstimateService, PayslipFilePreparer, PayslipService),
`llm` (AgreementSuggester, PayslipFieldExtractor (reads the whole payslip file with Claude and chooses the tariffavtale from the tariff register),
SeniorityAdvisor (ChatSeniorityAdvisor: the model assesses seniority months against column O of the register), their stubs,
PromptBuilder; `ChatApi` implementations `OpenAiChatApi` for Llama and OpenAI, `OpenRouterChatApi` and `ClaudeMessagesApi` (Anthropic),
the two that accept files; provider chosen by `LlmProvider`),
`ocr` (HeicConverter: turns iPhone HEIC/HEIF pictures into PNG with ImageMagick before they are sent to Claude),
`config` (LlmConfig wires the provider), `ratelimit`, `agreement` (YAML loader; TariffRegister loads
`src/main/resources/register/tariff-avtaler.json`, `lonnsgrupper.json` and `lonnstabeller.json`, exported from `Lansi_tariffregister.xlsx` with `tools/export_tariff_register.py`; `SalaryGroupRegister` gives KS, PBL, Virke barnehager and Virke helse their lønnsgrupper and pay tables, Oslo kommune and FUS keep their own files).

## Status of agreements
KS, Oslo kommune (nurse groups) and the private PBL, Virke (kindergartens, health) and FUS agreements are modelled. The state, Spekter and six more register rows (NHO 481/527, Spekter område 13 and Norlandia, Virke spesialisthelse and utdanning) are placeholders: they let a payslip show the right tariffavtale, and an estimate returns 422 with `unavailableReason`.
