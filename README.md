# Tariff Helper (pilot)

Helps public-sector workers in Norway check whether their previous work experience should give them
a higher salary under their collective agreement (tariffavtale).

**Status:** KS (municipalities), Oslo kommune (nurse groups only) and four private agreements (PBL, Virke
kindergartens, Virke health and social, FUS) are implemented. The state, Spekter and six more agreements from the
tariff register (NHO 481 and 527, Spekter område 13 and Norlandia, Virke spesialisthelse and utdanning) are
**not modelled**: they exist as placeholders, so a payslip can still show the right tariffavtale, and an estimate
request returns `422` with the reason (shown in `unavailableReason` on `GET /api/agreements`). See "State and
Spekter" below.

## How it works: two steps

The person does two things in the web page. They are not shown a list of agreements and do not pick one: the agreement
is worked out from the payslip.

**Step 1. Upload the payslip** (`POST /api/payslips/parse`)

- The file (PDF, JPG, PNG, WebP, TIFF, HEIC or HEIF) is handled in memory and never stored. Its type is decided from its
  first bytes, not its name. **The whole payslip is sent to Claude Sonnet**, either through OpenRouter
  (`LLM_PROVIDER=openrouter`) or directly to Anthropic (`LLM_PROVIDER=anthropic`), which reads it
  and returns the employer, job title, position percentage, full-time salary (or the monthly salary), stillingskode,
  lønnstrinn, seniority date and the most probable agreement and job type. Because a picture cannot be redacted first, the
  model sees everything on the payslip, including name and fødselsnummer; the privacy page says so. A password-protected
  PDF is opened on the server with the person's password and sent without protection; the password is never sent on.
  Pictures are turned upright and scaled down and sent as JPEG; iPhone HEIC/HEIF pictures are converted first.
  Every value Claude returns is checked in code (range, character whitelist, agreement and job category must be on the
  lists in the agreement files) or dropped. `fieldStatus` says per value whether it was read, calculated or not found.
  Without the chosen provider's key the app does not start. With another provider, a non-Claude OpenRouter model or
  `stub`, nothing is read and the person fills the form in.
- The code calculates the person's current salary at their own percentage, and the yearly salary when the payslip prints
  only a monthly one (Claude copies the monthly amounts). The AI never produces a salary figure.
- Claude also chooses the tariffavtale by comparing the payslip with the tariff register that is sent along in the system
  prompt (the model must always pick one row, marking a guess `low`; the form then tells the person the choice is
  uncertain and they can change it): columns B to G of the sheet "Avtaler" in `Lansi_tariffregister.xlsx` (who is covered, parties, typical employers and
  occupations), kept as `src/main/resources/register/tariff-avtaler.json` (regenerate with `tools/export_tariff_register.py`).
  For the chosen agreement the model also picks one **lønnsgruppe** (salary group) from the groups of the sheet "Lønnsgrupper"
  (name, examples, what sets the group apart). The form shows the groups as radio buttons with the model's pick marked "Vårt forslag";
  the person can change it. The pay tables (sheet "Lønnstabeller") are never sent to the model: the code looks up the pay for the chosen group.
  The answer must be a row of the register (each row has an agreement file; those without rules are placeholders), otherwise the agreement is suggested from the
  employer name (see below). The person only checks the values and answers the
  work-history questions.

**Step 2. Estimate** (`POST /api/estimates`)

1. **Seniority months.** For the dated work history the model assesses how many months count, against the seniority
   rules of the agreement (column O of the tariff register); the code checks the answer and falls back to its own
   month-by-month calculation (`SeniorityCalculator`) when there is no usable answer. Undated total-time answers are
   always calculated in code.
2. **The code does the pay.** It looks up the minimum pay step, converts the person's current pay to a full-time
   figure, compares with the seniority the payslip shows (if given), and sets the confidence level. The model never
   produces a salary figure.
3. **One model call in this step** (the seniority assessment). It is skipped with `LLM_PROVIDER=stub`, when there are no
   dated periods, or when the agreement has no rules text. There is no model-written explanation any more.

The result is a range: *what counts* up to *what counts if the employer accepts the uncertain periods*.

`GET /api/agreements` is kept in the API (for tools, tests and a later manual path) but the UI does not use it.

### Agreement from the employer name (rules, tried in this order)

Runs inside Step 1, on the employer read from the payslip. Step 2 runs it again only if no `agreementId` is sent.
Fixed rules go first. Only if they cannot decide, Claude is asked with the employer name and job title only. Its
answer must be JSON with an id from the allowlist, or it is treated as `unknown`.

| Employer name (lowercase, trimmed) | Agreement | Confidence |
|---|---|---|
| contains `oslo kommune`, starts with `bydel `, or contains `sykehjemsetaten` / `velferdsetaten` / `helseetaten` | `oslo-kommune` | high |
| ends with ` kommune` | `ks-hta` | high |
| matches `helse … hf`, ends with ` hf`, or contains `sykehus` (incl. `universitetssykehus`) | `spekter` | medium |
| contains `universitet`, `forsvar`, `kriminalomsorg`, `skatteetaten`, the word `nav`, or `politi…` (not `politisk`) | `staten` | medium |
| anything else | Claude, else none | |

`source` in the answer is `rules`, `ai` or `none`. State and Spekter can be suggested, but an estimate for them still returns `422`.

### Confidence (code only, never from Claude)

- `high`: agreement chosen by the person or matched by rules with high confidence, no uncertain periods, no payslip conflict.
- `medium`: uncertain periods, a medium match (or any AI match), a job group derived from stillingskode or job title,
  or payslip seniority that is more than 1 year below, or above, the counted years.
- `low`: the agreement came from the AI below high confidence, or the lønnstrinn is not on the position's pay ladder.

`reasons` always lists why, in plain English. The level is a label, not a probability.

### Credited seniority from the payslip

- `lonnstrinn` (Oslo only, the ladders have step numbers): credited years = the lowest seniority year with that step.
  Example: nurse (2601) trinn 26 = 3 years. A trinn not on the ladder gives no comparison and low confidence.
- `ansiennitetsdato` (any agreement; the only option for KS, which has no step numbers in the YAML yet):
  whole months from that month to now, divided by 12.
- The result is `creditedVsCounted`. Claude gets only the conclusion ("the employer currently credits about 3 years;
  the rules count about 12 years"), never the payslip values.

## KS rules implemented (HTA § 12.1, pay tables from 1 May 2026)

| Experience | Job with education requirement (nurse, barnehagelærer) | Job without (assistant) |
|---|---|---|
| Public service | counts in full | counts in full |
| Private service | counts if related to the position; partly related = uncertain; unrelated = no | counts in full |
| Care work (children, elderly, sick) | up to 3 years in total | up to 3 years in total |
| Work in the home | does not count | up to 6 years in total |
| Military service | counts in full | counts in full |
| Self-employment | uncertain (employer decides) | uncertain (employer decides) |

- Part-time counts as full time for the period, so position percentage does not reduce credit.
- A calendar month is counted once, even if several periods cover it. Paid work takes priority over care and home work.
- Minimum pay steps up at 6, 8, 10 and 16 completed years. The result is the **minimum** (garantilønn); employers may pay more.

Rules and pay tables live in `src/main/resources/agreements/ks-hta.yaml`. `AgreementRepositoryTest` checks every
pay figure and step increase against the published table.

## Private agreements (PBL, Virke, FUS)

Added from the Lansi guide pages (`src/main/resources/static`), which cite the agreement texts. Rules in all four: all
earlier public and private service counts in full, care work up to 3 years, work in the home up to 6 years for positions
without an education requirement. The figures were **not** checked against the original PDFs.

| Id | Pay table | Steps (years) | Caveat |
|---|---|---|---|
| `pbl` | 1 May 2026 mediation result | 0, 4, 8, 10, 16 | Preliminary: member vote was pending when sourced |
| `virke-barnehager` | 1 May 2026 Virke table | 0, 6, 8, 10, 16 | Rules assumed unchanged by the 2026 settlement |
| `virke-helse` | same Virke table | 0, 6, 8, 10, 16 | Private and non-profit employers only |
| `fus` | 1 May 2025 | 0, 4, 8, 10, 16 | Old table, agreement on extended validity |

The employer name cannot tell which private agreement applies, so these are chosen with `agreementId` only. They are
not matched from the employer name and the AI is not asked to choose between them. NHO 590 is not modelled (it counts
only experience "of importance for the position").

## Oslo kommune rules implemented (Dokument 25, pay tables from 1 May 2026)

Oslo has its own agreement. The seniority rules differ from KS, and pay comes from a pay frame (lønnsramme)
that gives a pay step (lønnstrinn) for each seniority year from 0 to 16.

| Experience | Oslo kommune |
|---|---|
| Public and private service with fixed agreed hours | counts in full, related or not, with or without an education requirement |
| Hourly or extra-help work | 700 hours in a year counts as 1 year (not modelled, shown as a caveat) |
| Care work (children, elderly, sick) | up to 2 years (a further 4 only for positions with special care functions, not assumed) |
| Work in the home | not mentioned in the rules: shown as uncertain, up to 2 years, sharing the care-work limit |
| Military service | counts in full |
| Self-employment | uncertain (employer decides) |

- Available job groups: nurse (stillingskode 58, ramme 2601), specialist nurse, public health nurse and midwife
  (59/60/61, ramme 3001), clinical nurse (94, ramme 3009). Other roles are not offered yet.
- The figures are for the **lowest alternativ** of the ramme. Employers often offer a higher alternativ, which can be
  negotiated at hiring, so the real offer may be higher. Seniority and pay step cannot be negotiated.
- Rules and pay: `src/main/resources/agreements/oslo-kommune.yaml`. `AgreementRepositoryTest` checks every pay year of
  the three ladders against the published tables.
- Per-agreement seniority behaviour is set in the `rules` block of each YAML file (`privateService`, `homeWork`, care and home limits).

## State and Spekter (no estimate, on purpose)

- **State (Hovedtariffavtalen i staten):** pay is agreed individually at hiring, from the duties, education and relevant
  experience. The agreement has no fixed credit rules for private work, care work or work in the home, and seniority on a
  ladder starts at the first day in the position, so any calculation would be guesswork. The employer must review pay
  within 12 months of hiring. The app says this instead of giving a number.
- **Spekter (hospitals):** rules are in Del B § 4.13 "Lønnsansiennitet" and minimum pay is a yearly negotiated table by
  position group (steps at 0, 4, 8, 10, 16 years), but only 2020-2021 tables and the contents list could be read. Pay also
  differs between trusts. To finish it, the current A2 protocol, Del B and the position-group list are needed as PDF files.

## Requirements

- Java 21
- Maven 3.9+

## Run and test

```bash
mvn verify            # unit and integration tests, no external calls
mvn spring-boot:run   # http://localhost:8080 (override with PORT)
```

## Endpoints

| Method | Path | Purpose |
|---|---|---|
| GET | `/api/agreements` | Agreements, their status (`available` or `placeholder`) and job categories. Kept, but not used by the UI |
| POST | `/api/payslips/parse` | **Step 1.** Upload a payslip (PDF, JPG, PNG, WebP, TIFF, HEIC or HEIF): read the form values and suggest the agreement, for the person to check |
| POST | `/api/estimates` | **Step 2.** Submit the checked values and work history, get an estimate |
| GET | `/actuator/health` | Health check |

Full reference for the three `/api` endpoints (purpose, request fields, how the response is decided, every response
field, errors): [docs/API.md](docs/API.md).

### Step 1: read a payslip

```bash
curl -F "file=@payslip.pdf;type=application/pdf" http://localhost:8080/api/payslips/parse
```

- A PDF (at most 2 MB and 5 pages) or a picture in JPG, PNG, WebP, TIFF, HEIC or HEIF (at most 8 MB; only the first page of a TIFF is read).
  The whole file is sent to Claude, which reads it (see `docs/API.md` section 3). HEIC/HEIF (iPhone) pictures are first
  converted to PNG by ImageMagick with HEIF support (`OCR_HEIC_COMMAND`, default `magick`; the Dockerfile installs it);
  without it those pictures get a `400` that says conversion is not available, and the person can upload a PDF, JPG or PNG
  or type the values in. Phone photos are turned upright from their EXIF tag and scaled to at most 2000 px.
  The model can misread a value; the person checks every value before the estimate.
- A password-protected PDF gets a `400` that says so; the page then asks for the password and sends it again in an
  optional `password` field. It only opens the file: it is never stored, logged or echoed in an error.
- Answer: `employerName`, `jobTitle`, `positionPercent`, `annualSalaryFullTime` (as printed),
  `currentAnnualSalary` (calculated by the application), `stillingskode`, `lonnstrinn`, `ansiennitetsdato`, and
  `agreement`: the agreement suggested from the employer (`agreementId`, `name`, `status`, `confidence`, `reason`,
  `source` = `rules` or `ai`, `jobCategory`). Any value is `null` when it was not found or did not pass the checks.
- The person checks the values and the agreement in the UI, answers the work-history questions, and the page then
  calls `POST /api/estimates` with the agreement id and job category from this answer. If no agreement was suggested,
  the page asks for the employer name again; the estimate then returns `422` if it still cannot be determined.

### Step 2: request an estimate

See `requests/sample-estimate.json`, or `requests/sample-estimate-employer.json` for an estimate from the employer
name and payslip values (Postman or curl):

```bash
curl -X POST http://localhost:8080/api/estimates \
  -H "Content-Type: application/json" \
  -d @requests/sample-estimate.json
```

- `agreementId`: optional. Without it, `employerName` is required and the agreement is suggested from it
  (`400` if both are missing, `422` with `availableAgreements` if no agreement can be determined).
- `jobCategory`: optional, an id from `GET /api/agreements`. For KS, PBL, Virke barnehager and Virke helse it is the **lønnsgruppe id**
  from the register (for example `KS-05`) and is required. For Oslo kommune it is derived from `stillingskode`
  (58 nurse, 59/60/61 specialist nurse, 94 clinical nurse) or `jobTitle` when missing; otherwise `400` lists the options.
- `suggestedAgreementId`, `suggestedJobCategory`: optional ids (letters, digits, `_`, `-`). What the AI suggested on the form, sent back
  unchanged. They never change the estimate; with the final choice they are written as one anonymous line to `FEEDBACK_FILE`
  (default `data/suggestion-feedback.jsonl`, empty = off) to follow the accuracy of the suggestions.
- `employerName`, `jobTitle`: letters, digits, spaces and `. , & ( ) / ' -` only; 2 to 100 and up to 60 characters.
- Payslip values (all optional): `stillingskode` (up to 7 digits), `lonnstrinn` (1 to 100),
  `ansiennitetsdato` (`yyyy-MM`, between 1950-01 and the current month).
- `positionPercent` and `currentAnnualSalary`: the person's **current** job. The salary is what they actually earn per
  year at that percentage; the app converts it to full time. Both are optional (`positionPercent` 0 to 100, up to two decimals). For
  someone without a fixed position (for example a tilkallingsvikar at 0%) or without a known salary, the response has
  no `currentFullTimeSalary` and no `differenceFromCurrent`; `estimatedMinimumSalary` is then the agreement's
  full-time pay for the counted seniority, and a caveat says it is not what the person earns.
- Each entry in `experiences`:
  - `kind`: `public_service`, `private_service`, `self_employed`, `care_work`, `home_work`, `military_service`,
    `au_pair` (counts in full in every agreement: the owner's decision)
  - `relevance`: `related`, `partly_related` or `unrelated`. Required only for `private_service` when the job requires education.
  - `startDate`, `endDate`: `yyyy-MM`, between 1950-01 and the current month
  - `country`: 2-letter code. `workType` (optional): lowercase letters, digits, underscore. `positionPercent` (optional): informational.
- `screening` (optional): the questions asked before the estimate, answered as total time (`years`, `months`) without
  dates: `workInNorway`, `workAbroad` (with an optional `selfEmployed` part), `auPair`, `militaryService`, `childCare`,
  `otherHome` (`type` = `care_work` or `home_work`) and `periodsOverlap` (`no`, `yes`, `unsure`). Mark an answer
  `approximate: true` when unsure. It sits beside `experiences`, uses the same agreement rules, and gives a range when
  periods may have overlapped. The estimate is then preliminary. See `requests/sample-estimate-screening.json` and
  `docs/API.md`.

### Response

All salary figures are annual, full time. Main fields: `countedYears`, `countedYearsIfAllAccepted`, `enteredYears` (all entered periods added up, display only),
`estimatedMinimumSalary` (min/max), `differenceFromCurrent` (negative = already above the minimum),
`perExperience` (months counted and why), `caveats`, `disclaimer`, and:

- `agreementSuggestion` (only when `agreementId` was not given): `agreementId`, `confidence`, `source`, `assumed: true`.
- `confidence`: `level` (`high`, `medium`, `low`) and `reasons`.
- `creditedVsCounted` (only when payslip values allow it, otherwise null): `creditedYears`, `countedYears`,
  `additionalYears` (counted minus credited, never below zero), `basis` (`lonnstrinn` or `ansiennitetsdato`).

Errors: `400` invalid input, `404` unknown agreement, `422` agreement without rules yet, `429` too many requests, the AI service failing never fails a request: the code's own calculation is used instead.

## Postman

Import `postman/tariff-helper.postman_collection.json` (29 requests: KS, Oslo, not-available agreements, error
cases, payslip upload, payslip values and screening answers, each with checks on the expected numbers). The `baseUrl` variable defaults to `http://localhost:8080`.
The payslip upload request has an empty `file` field: choose a PDF in its Body tab before sending. You can use
`src/test/resources/payslips/sample-payslip.pdf` (invented data, Oslo kommune nurse). Without a model
(`LLM_PROVIDER=stub`) the upload answers `200` with all values empty, so use a Llama, OpenAI or Anthropic provider to see
the values filled in.
To run the whole collection, start the app with a higher rate limit, otherwise some requests return `429`:

```powershell
$env:RATE_LIMIT_PER_MINUTE = "100"
mvn spring-boot:run
```

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `PORT` | 8080 | HTTP port |
| `LLM_PROVIDER` | anthropic | `anthropic` (Claude Sonnet 5.5, reads payslips), `openrouter` (reads payslips with a Claude model), `llama`, `openai`, or `stub` (no external calls; the form stays empty) |
| `OPENROUTER_API_KEY` | none | OpenRouter key, required when `LLM_PROVIDER=openrouter`. Never commit it. |
| `OPENROUTER_MODEL` | anthropic/claude-sonnet-5.5 | Any model id from openrouter.ai/models. Payslips are read only with an `anthropic/...` model |
| `LLAMA_BASE_URL` | http://localhost:11434 | Llama server. For a hosted provider use its OpenAI-compatible base URL without `/v1`, for example `https://api.groq.com/openai` |
| `LLAMA_API_KEY` | none | Key from the hosted Llama provider. Not needed for local Ollama. Never commit it. |
| `LLAMA_MODEL` | llama3.1 | Model name as the provider spells it, for example `llama-3.3-70b-versatile` on Groq |
| `ANTHROPIC_API_KEY` | none | Required for the default provider (`anthropic`). The app refuses to start without it. Never commit it. |
| `CLAUDE_MODEL` | claude-sonnet-5-5 | Claude model for reading the payslip and for the agreement suggestion |
| `RATE_LIMIT_PER_MINUTE` | 5 | Max requests to `POST /api/estimates` and `POST /api/payslips/parse` together, per client address per minute (`429` with `Retry-After` above this) |
| `RATE_LIMIT_PER_DAY` | 500 | Max of those requests for the whole service per UTC day. This caps Claude spend. |
| `RATE_LIMIT_ENABLED` | true | Turn the limiter off (local testing only) |
| `BOOKING_URL` | the Calendly link | Where "book en samtale" opens (must start with `https://`). Empty hides the booking button. Served to the page by `GET /api/config` |
| `OCR_ENABLED` | true | Turn HEIC/HEIF (iPhone) picture conversion off. Those pictures then get a clear "not available" message. The name is kept from the OCR days |
| `OCR_HEIC_COMMAND` | magick | The ImageMagick program (with HEIF support) that turns HEIC/HEIF pictures into PNG |
| `OCR_TIMEOUT_SECONDS` | 90 | How long one HEIC conversion may take |
| `OCR_MAX_SIDE` | 3000 | Longest side in pixels a converted HEIC picture is scaled to |
| `FORWARD_HEADERS` | none | Set to `native` only behind a trusted proxy/load balancer, so limits use the real client address |
| `CORS_ALLOWED_ORIGINS` | empty (closed) | Comma-separated browser origins allowed to call `/api/**`, for example the front end URL |

Hosted Llama (for a web deployment, where `localhost` Ollama is not available), here with Groq:

```bash
export LLM_PROVIDER=llama
export LLAMA_BASE_URL=https://api.groq.com/openai
export LLAMA_API_KEY=your-key-here
export LLAMA_MODEL=llama-3.3-70b-versatile
mvn spring-boot:run
```

Local Ollama needs only `ollama pull llama3.1` and `mvn spring-boot:run`. The estimate never calls a model, so the numbers
are the same with the stub. Hosted calls may cost API tokens depending on the provider.

## Docker

```bash
docker build -t tariff-helper .
docker run -p 8080:8080 -e LLM_PROVIDER=llama -e LLAMA_BASE_URL=https://api.groq.com/openai \
  -e LLAMA_API_KEY=your-key-here -e LLAMA_MODEL=llama-3.3-70b-versatile tariff-helper
```

The image has no key in it. It installs ImageMagick (with HEIF support) so iPhone pictures can be converted before they are sent to
the model. The limiter is in memory and per instance, so with several instances each has its own limits.

## Privacy

- Nothing you type is stored. No database. The one exception is an anonymous line per estimate with the AI's suggested and the final
  tariffavtale and lønnsgruppe (ids only), see `suggestedJobCategory` above.
- Request and response bodies, prompts and model answers are never logged (only status codes, timings, token counts).
- Error responses name the invalid field but never echo submitted values.
- `workType`, `country`, `employerName` and `jobTitle` accept only safe characters, because they may be placed in an
  LLM prompt. The employer name is never logged.
- **Owner decision: the dated work history goes to the model.** The estimate (Step 2) sends one call with the seniority
  rules of the agreement (column O of the tariff register) and, for each dated period, kind, country, relevance,
  `workType`, start and end month and the entered length. No employer names, no pay, no payslip values. The model
  decides the months that count; the code checks them (never more than entered, no calendar month counted twice, a
  plain-text note) and looks up the pay step itself. A failed or rejected answer falls back to the code's own
  calculation (`SeniorityCalculator`) with a caveat. The undated screening answers stay in code. With `LLM_PROVIDER=stub`
  nothing is sent. The page's privacy text says so.
- With a hosted provider (`LLM_PROVIDER=llama` with a hosted `LLAMA_BASE_URL`, `openai` or `anthropic`), the current pay
  from the form is never sent to that provider.
  When the rules cannot match the employer, the employer name and job title (and nothing else) are sent for the agreement suggestion (Step 1).
  Payslip values typed into the estimate (stillingskode, lønnstrinn, ansiennitetsdato) are never sent; only the code's
  conclusion is. **If a payslip (PDF or picture) is uploaded to `POST /api/payslips/parse`, the whole file is sent to
  Claude (Anthropic)**, directly or through OpenRouter depending on `LLM_PROVIDER`, unredacted, because a picture cannot be masked first; it can contain name, fødselsnummer, address
  and account number. Through OpenRouter, the request allows only Anthropic as host, with no fallback and only an
  endpoint that does not collect data; OpenRouter itself still receives the file, so check its logging and retention
  settings. The page's privacy text describes the OpenRouter setup. It is handled in memory, never stored by this application and never logged. Only the values the
  form needs are used from the answer, each checked in code. See `docs/API.md` section 3.
  Check the provider's data retention and training terms and tell users before a real pilot. With local Ollama,
  nothing leaves your machine.

## Layout

```
com.tariffhelper
├── api         controllers, request/response types, exception handler
├── domain      Agreement, JobCategory, Rules, SalaryStep, results, enums
├── service     SeniorityCalculator (code fallback), SalaryEstimator, EstimateService, AgreementMatcher,
│               JobCategoryResolver, AgreementSuggestionService, CreditedSeniorityCalculator, ConfidenceAssessor,
│               PayslipFilePreparer, PayslipService
├── llm         ChatApi (ClaudeMessagesApi, OpenRouterChatApi, OpenAiChatApi), PromptBuilder,
│               ChatPayslipFieldExtractor (reads the payslip and chooses the tariffavtale from the register),
│               ChatSeniorityAdvisor (assesses seniority months against column O), ChatAgreementSuggester,
│               and a stub for each
├── ocr         HeicConverter (turns iPhone HEIC/HEIF pictures into PNG before they are sent to Claude)
├── config      LlmConfig (chooses the provider or the stubs), WebConfig (rate limiting, CORS)
├── ratelimit   RateLimiter, RateLimitFilter (429 on POST /api/estimates and /api/payslips/parse)
└── agreement   AgreementRepository (agreements/*.yaml), TariffRegister (register/tariff-avtaler.json),
                SalaryGroupRegister (register/lonnsgrupper.json and lonnstabeller.json)
```

The register files come from `Lansi_tariffregister.xlsx`: the sheet "Avtaler" (columns B to G, and O), "Lønnsgrupper" and "Lønnstabeller"
(Oslo kommune and Staten are left out of the pay tables). Regenerate them with
`python -I tools/export_tariff_register.py <xlsx> src/main/resources/register`.

For KS, PBL, Virke barnehager and Virke helse the lønnsgrupper (only rows marked `candidate`) and the pay tables (only rows with status
`Publisert` valid today) are loaded from these files at startup; their YAML files keep only the seniority rules. Oslo kommune and FUS
(historical in the register) keep the tables in their own files. The pay tables were checked against the former YAML tables: identical.
```

## Known gaps in the Oslo rules (not verified)

- The seniority rules come from the 2022-2024 Dok. 25 (chapter 12) and Lektorlaget's guide (numbered § 9.8 in the later
  agreements); a summary of the 2026 settlement reports no change. The 2026-2028 agreement text was not read.
- Helsefagarbeider, barnehage and assistant roles are missing: their pay frames could not be read (PDFs came back
  as binary, one union site blocks automated reading).
- Higher alternativ (negotiated), local supplements and Oslo's stabiliseringstillegg are not included.
- Work in the home and self-employment are not covered by the rules we found, so they are only ever shown as uncertain.

## Known gaps in the KS rules (not verified)

- The final text of the 2026 agreement (mediated May 2026, member vote closed 18 June) was not read. Section 12 is assumed
  unchanged from the 2024-2026 agreement. The pay tables are the ones valid from 1 May 2026.
- How work abroad is treated is not covered by the sources found. The user is told the employer decides.
- Whether the 3-year care limit and the 6-year home-work limit add together is unconfirmed (the code applies both).
- Mapping of helsefagarbeider and assistant positions to education requirement and pay group is an assumption, shown to the user.
- Not modelled: the age-18 start, the 14-hours-a-week threshold for hourly-paid work, documentation.
  These are shown as caveats.
- Some employers apply a seniority change only from the date documents arrive. This limits back pay and is shown as a caveat.

## Next steps

1. Finish Spekter and the missing Oslo job groups (helsefagarbeider, barnehage, assistants): needs the PDFs that could not be read here (see above).
2. Deploy (free option) and test from Postman.
3. Check the agreement suggestion and the payslip reading on known cases; try smaller models.
