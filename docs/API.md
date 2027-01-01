# REST API reference

Tariff Helper has three endpoints. The web page uses two, in this order: **Step 1** `POST /api/payslips/parse` (upload
the payslip) and **Step 2** `POST /api/estimates` (the estimate). `GET /api/agreements` is kept for tools and tests; the
page does not show agreements to the person. Base URL when running locally: `http://localhost:8080`.
Request and response bodies are JSON (`Content-Type: application/json`), except the payslip upload, which is
`multipart/form-data`. Dates are `yyyy-MM` (year and month only).

| Method | Path | Purpose | Calls an LLM? | Rate limited? |
|---|---|---|---|---|
| GET | `/api/agreements` | List agreements and job categories. Kept, but not used by the web page | No | No |
| POST | `/api/estimates` | Calculate seniority and minimum pay from a work history | Yes: the dated work history (no employer names, no pay) with the agreement's seniority rules, for the months of seniority; and the employer name and job title to suggest the agreement if needed | Yes |
| POST | `/api/payslips/parse` | Read the form values from a payslip (PDF, JPG, PNG, WebP, TIFF, HEIC or HEIF) and suggest the agreement from the employer, for the person to check | Yes: the whole payslip (unredacted), then (only if Claude chose no agreement) the employer name and job title | Yes |

Principle behind all of them: **the code calculates pay, the LLM suggests or reads.** Pay steps, salaries,
differences, credited years and confidence levels are computed in Java from `src/main/resources/agreements/*.yaml`.
The LLM never produces or changes a number, and anything it returns is checked against an allowlist before use.

---

## 1. `GET /api/agreements`

### Purpose
Gives the front end what it needs to build the form: which agreements exist, whether an estimate is possible for
each, and which job categories can be chosen. Internal rules and pay tables are not exposed.

### Request
No body, no parameters.

### How the response is decided
The list is every YAML file loaded by `AgreementRepository` at startup, mapped one-to-one (`AgreementSummary.from`).
Nothing is calculated and no LLM is involved.

### Response `200`
A JSON array. One element per agreement:

| Field | Type | Meaning |
|---|---|---|
| `id` | string | Agreement id. Use it as `agreementId` in `POST /api/estimates`. Currently `fus`, `ks-hta`, `nho-helse-481`, `nho-pleie-527`, `oslo-kommune`, `pbl`, `spekter`, `spekter-norlandia`, `spekter-omrade-13`, `staten`, `virke-barnehager`, `virke-helse`, `virke-spesialisthelse`, `virke-utdanning`. |
| `name` | string | Display name, for example `KS Hovedtariffavtalen (kommuner)`. |
| `sector` | string | `municipal`, `municipal-oslo`, `health-trusts` or `state`. |
| `status` | string | `available` (estimates work) or `placeholder` (listed, but `POST /api/estimates` returns `422`). |
| `unavailableReason` | string or null | Why a `placeholder` agreement cannot be estimated. Null when `available`. |
| `usesLonnsgrupper` | boolean | `true` when `jobCategories` are lønnsgrupper from the tariff register (shown as radio buttons), `false` for Oslo kommune (a list of job types). |
| `jobCategories` | array | Choices for `jobCategory`. Each is `{ "id": "KS-05", "label": "3-årig høyere utdanning", "examples": "Sykepleier, ..." }`; `examples` is null when the register has none. Empty for placeholders. |

Example (shortened):

```json
[
  {
    "id": "ks-hta",
    "name": "KS Hovedtariffavtalen (kommuner)",
    "sector": "municipal",
    "status": "available",
    "unavailableReason": null,
    "usesLonnsgrupper": true,
    "jobCategories": [
      { "id": "KS-01", "label": "Ingen formelle utdanningskrav", "examples": "Assistent, pleiemedarbeider, renholder, hjemmehjelp" },
      { "id": "KS-05", "label": "3-årig høyere utdanning", "examples": "Sykepleier, vernepleier, barnehagelærer, fysioterapeut, lærer" }
    ]
  },
  {
    "id": "staten",
    "name": "Hovedtariffavtalen i staten",
    "sector": "state",
    "status": "placeholder",
    "unavailableReason": "Pay is agreed individually at hiring ...",
    "jobCategories": []
  }
]
```

---

## 2. `POST /api/estimates`

### Purpose
The main endpoint. Given a person's work history and current pay, it works out how many years of seniority count under
the agreement, the minimum pay that seniority gives, and how that compares with what the person earns now.

**Seniority months (owner decision).** For the dated work history, `ChatSeniorityAdvisor` sends the model the agreement's
seniority rules (column O of the sheet "Avtaler", `register/tariff-avtaler.json`) and, per period, kind, country,
relevance, `workType`, start and end month and the entered length. The model answers months that count and months that
count only if the employer accepts them, with a short note. The code rejects the whole answer if a period gets more months
than were entered, if a calendar month would count twice over all periods, or if a number is missing or not whole; it
then uses `SeniorityCalculator` and adds a caveat. The notes pass a character whitelist. Pay and pay steps are looked up in
code from the months. The undated screening answers are always handled in code. With `LLM_PROVIDER=stub` the code
calculation is used and nothing is sent.

### Request
See `requests/sample-estimate.json` and `requests/sample-estimate-employer.json`.

```json
{
  "agreementId": "ks-hta",
  "jobCategory": "nurse",
  "positionPercent": 80,
  "currentAnnualSalary": 480000,
  "experiences": [
    { "country": "NO", "kind": "public_service", "startDate": "2015-08", "endDate": "2019-06" },
    { "country": "PL", "kind": "private_service", "relevance": "related", "workType": "hospital_nurse",
      "startDate": "2019-09", "endDate": "2022-05" }
  ]
}
```

**Top-level fields**

| Field | Required | Rules and meaning |
|---|---|---|
| `agreementId` | no | Max 40 characters. An id from `GET /api/agreements` (the page passes the one from Step 1). If omitted, `employerName` is required and the agreement is suggested from it. |
| `jobCategory` | no | Max 60 characters. An id from that agreement's `jobCategories`: the lønnsgruppe id (for example `KS-05`) for KS, PBL, Virke barnehager and Virke helse, where it is required. Only for Oslo kommune is it derived when omitted (see below). |
| `suggestedAgreementId`, `suggestedJobCategory` | no | Ids (letters, digits, `_`, `-`, up to 60). What the AI suggested on the form. They never change the estimate. When given, the suggestion and the final choice are written as one anonymous line (ids and time only) to the feedback file (`app.feedback.file`, default `data/suggestion-feedback.jsonl`; empty turns it off), so the accuracy of the AI's suggestions can be followed. A failing write never fails the estimate. |
| `positionPercent` | no | 0 to 100 with up to two decimals (for example 91.62). The person's **current** position percentage. With 0 or no value there is no comparison. |
| `currentAnnualSalary` | yes | Greater than 0, at most 5,000,000. What the person actually earns per year at `positionPercent`. The app converts it to full time. |
| `experiences` | yes | List of 0 to 30 entries (below). |
| `employerName` | conditional | 2 to 100 characters, same character whitelist as the payslip employer name. Required when `agreementId` is missing. |
| `jobTitle` | no | Up to 60 characters, same whitelist. Used to derive `jobCategory`. |
| `stillingskode` | no | Up to 7 digits. From the payslip. Used to derive `jobCategory` (Oslo) and nothing else. |
| `lonnstrinn` | no | 1 to 100. Pay step from the payslip. Used only to work out the years the employer already credits. |
| `ansiennitetsdato` | no | `yyyy-MM`, between 1950-01 and the current month. The seniority date from the payslip. |

**Each entry in `experiences`**

| Field | Required | Rules and meaning |
|---|---|---|
| `kind` | yes | `public_service`, `private_service`, `self_employed`, `care_work`, `home_work`, `military_service`, `au_pair` (case-insensitive). |
| `startDate`, `endDate` | yes | `yyyy-MM`. Both between 1950-01 and the current month. `endDate` must not be before `startDate`. Both months are included. |
| `country` | yes | 2-letter code, for example `NO`. Informational. |
| `relevance` | conditional | `related`, `partly_related`, `unrelated`. Required only for `private_service` when the agreement credits private service by relevance (KS) and the job requires education. |
| `workType` | no | Lowercase letters, digits, underscore, 1 to 60 characters. Sent to the model with the dated history for the seniority assessment. |
| `positionPercent` | no | 1 to 100. Informational: part-time counts as full time, so it does not change the result. |

The payslip fields (`stillingskode`, `lonnstrinn`, `ansiennitetsdato`) are **never sent to the LLM**. Only the code's
conclusion about them is.

**`screening`: the questions asked before the estimate (optional).** Answers as total time, without dates, beside the
dated `experiences`. Every answer is optional and one with no time is ignored. Part-time work is stated as the time the
person was employed, not converted to full time. Time is `{ "years": 0-60, "months": 0-11 }`. Set `approximate: true` on
an answer the person is not sure of.

```json
"screening": {
  "workInNorway":    { "duration": { "years": 5, "months": 3 }, "selfEmployed": { "years": 1 }, "approximate": false },
  "workAbroad":      { "duration": { "years": 2 } },
  "auPair":          { "duration": { "years": 1 } },
  "militaryService": { "duration": { "years": 1 }, "country": "NO" },
  "childCare":       { "children": 2, "duration": { "years": 2, "months": 6 } },
  "otherHome":       { "type": "care_work", "duration": { "years": 1 } },
  "periodsOverlap":  "unsure"
}
```

| Answer | Counted as |
|---|---|
| `workInNorway`, `workAbroad` | Work. The questions do not ask whether it was public or private, so it is treated as private service with unknown relevance: full where the agreement credits all private service (Oslo) or the position has no education requirement (KS), otherwise **possible** (KS, education required). `country` has no effect. |
| `workInNorway.selfEmployed`, `workAbroad.selfEmployed` | The part of the total that was own firm. Counted as `self_employed` (possible). Cannot be longer than the total (`400`). |
| `auPair` | `au_pair`: earns nothing (see the table above). |
| `militaryService` | `military_service`: counts in full. For a `country` other than `NO` the entry says the rules we found do not name the country and the employer decides; the number is the same. |
| `childCare` | `care_work`, capped by the agreement's care limit. `children` is stored for the form but does not change the result. |
| `otherHome` | `type` is required when there is time: `care_work` (children, elderly or sick people) or `home_work` (other work in the home). Each follows its own row above. |
| `periodsOverlap` | `no`, `yes` or `unsure`. See below. |

**Overlap.** Totals have no dates, so overlap cannot be removed exactly. With `no` the answers are added. With `yes`,
`unsure`, or no answer when there is more than one period (the dated `experiences` count as one more block), the result is
a range: the low end is what is certain if every period overlapped as much as it could (counted months, never below the
largest single period), the high end is everything added up (counted plus possible months). The agreement rules and
limits are the same ones used for dated periods; this adds no rule. The range lowers confidence and the entries say so.

Each summary answer appears in `perExperience` after the dated entries, with `index` continuing from them and a note
that starts with its name, for example `Work in Norway (summary answer, no dates): ...`. Using any answer adds the
caveat "preliminary estimate" and a confidence reason. Enter each period once, either with dates or as a total; a period
given both ways would count twice.

### How the response is decided
`EstimateService.estimate` runs these steps in order. The first failing step ends the request with the error shown.

1. **Payslip date check.** `ansiennitetsdato` outside 1950-01 to now gives `400`.
2. **Choose the agreement.**
   - `agreementId` given: it must exist, else `404`. The confidence reason will say "You chose the agreement".
   - Not given: `employerName` is required (`400` if both are missing). The agreement suggestion logic (section 3) runs and the
     top suggestion is used. It is flagged `assumed: true` in `agreementSuggestion`. If nothing is suggested the answer is
     `422` with `availableAgreements`.
3. **Is the agreement modelled?** (Lønnsgrupper and pay tables of KS, PBL and Virke come from `register/lonnsgrupper.json` and `lonnstabeller.json`, exported from the sheets "Lønnsgrupper" and "Lønnstabeller": only `candidate` groups, and pay rows with status `Publisert` valid today. The pay is the annual salary (column F) of the step for the counted whole years (column E).) `status: placeholder` (`staten`, `spekter`, `nho-helse-481`, `nho-pleie-527`, `spekter-norlandia`, `spekter-omrade-13`, `virke-spesialisthelse`, `virke-utdanning`) gives `422` with the `unavailableReason`.
4. **Choose the job category.** In this order: the given `jobCategory` (must belong to the agreement, else `400` listing
   the options), then the `stillingskode` and then keywords in `jobTitle`, both only for Oslo kommune (58 nurse, 59/60/61 specialist nurse, 94 clinical nurse). If none works, `400` lists the options. For the other agreements the lønnsgruppe must be given. The source is remembered because a derived category lowers confidence.
5. **Validate experiences.** Dates must be 1950-01 to now. A missing `relevance` where it is required gives `400` naming the
   entry number (`experiences[2].relevance ...`), never the values.
6. **Count seniority.** Works in whole calendar months.
   - **Dated periods, assessed by the model.** When there are dated periods, the agreement's register row has a seniority
     rules text (column O) and a provider is configured, `ChatSeniorityAdvisor` asks the model for the months that
     count and the months that count only if the employer accepts them. The code rejects the answer if a period gets
     more months than were entered, if a calendar month would count twice, or if the format is wrong.
   - **Fallback, `SeniorityCalculator`.** Without a usable answer (stub provider, failed call, rejected answer, no rules
     text) the code counts the dated periods itself:
     - Each period gets a credit type from its `kind` and the agreement's rules (table below).
     - A month covered by several periods is counted once, by the strongest type (order: full, possible,
       paid-not-credited, care, home, home-possible, not credited). Paid work beats care and home work.
     - Care work and home work are then capped by the agreement's yearly limits, in entry order.
   - Result: **counted months** (certain) and **possible extra months** (count only if the employer accepts them).
   - If `screening` has any answer with time, `ScreeningSeniorityCalculator` adds it in code as described above (the same
     rules, with overlap handled as a range when it may exist).
7. **Look up minimum pay (`SalaryEstimator`).** `completedYears = months / 12` (rounded down). The step used is the one with
   the largest `fromYears` not above that. This is done twice: for counted months (gives `min`) and for counted plus
   possible months (gives `max`).
8. **Compare with current pay.** `currentFullTimeSalary = currentAnnualSalary * 100 / positionPercent`, rounded to whole
   kroner. `differenceFromCurrent = minimum pay - currentFullTimeSalary`, for both ends of the range.
9. **Credited seniority from the payslip (`CreditedSeniorityCalculator`).**
   - `lonnstrinn` is used if the pay ladder has step numbers (Oslo): credited years = the lowest seniority year with that
     step. A step not on the ladder gives no comparison.
   - Otherwise `ansiennitetsdato` is used: whole months from that date to now, divided by 12.
   - KS has no step numbers in its ladders yet, so for KS only `ansiennitetsdato` works.
10. **Confidence (`ConfidenceAssessor`).** Computed in code, see the table below.
11. **Caveats.** The job category note (if any) followed by the agreement's caveats, both fixed text from the YAML file,
    then one caveat saying how the seniority of the dated periods was decided (assessed by the model and checked, or
    calculated by the code because the model gave no usable answer), and the "preliminary estimate" caveat when
    `screening` was used.

**How each kind of experience is credited**

| `kind` | KS (job requires education) | KS (no education requirement) | Oslo kommune |
|---|---|---|---|
| `public_service` | counts | counts | counts |
| `military_service` | counts | counts | counts |
| `private_service` | `related` counts, `partly_related` (or missing) is possible, `unrelated` does not count | counts | counts |
| `self_employed` | possible | possible | possible |
| `care_work` | counts, up to 3 years in total | counts, up to 3 years in total | counts, up to 2 years in total |
| `home_work` | does not count | counts, up to 6 years in total | possible only, up to 2 years, sharing the care limit |
| `au_pair` | does not count | does not count | does not count |

`au_pair` earns nothing because the rules we have modelled do not credit it and no source for a rule was found. The
note on the entry says the employer may assess it. It never takes a month away from a period that does count. If you
find the rule and its source, add it to the agreement's YAML file and to `SeniorityCalculator` together.

"Possible" means it goes into `countedYearsIfAllAccepted` but not `countedYears`. Limits come from the `rules` block of
each YAML file.

**How the confidence level is decided**

Start at `high`, then lower it:

| Condition | Effect |
|---|---|
| Agreement matched by fixed rules with medium confidence | `medium` |
| Agreement came from the LLM | `medium`, and `low` if the model's own confidence was not `high` |
| At least one period only counts if the employer accepts it | `medium` |
| Job category taken from `stillingskode` or `jobTitle` | `medium` |
| Any `screening` answer used (total time without dates) | `medium`, with the reason "preliminary estimate" |
| An answer marked `approximate` | `medium` |
| Periods may overlap (`periodsOverlap` is `yes`, `unsure` or missing, with more than one period) | `medium` |
| `lonnstrinn` not on the pay ladder | `low` |
| Payslip credits more than 1 year fewer than counted | `medium` |
| Payslip credits more than counted | `medium` |
| Agreement chosen by the person, or matched by rules with high confidence, and none of the above | `high` |

The level is a label, not a probability. `confidence.reasons` always lists the reasons in plain English.

### Response `200`
All salary figures are annual and for a full-time (100%) position, in NOK.

```json
{
  "agreementApplied": "KS Hovedtariffavtalen (kommuner)",
  "rulesValidFrom": "2026-05-01",
  "jobCategory": "Sykepleier",
  "salaryGroup": "201",
  "currentFullTimeSalary": 600000,
  "countedYears": 7.58,
  "countedYearsIfAllAccepted": 7.58,
  "enteredYears": 8.5,
  "estimatedMinimumSalary": { "min": 523600, "max": 523600 },
  "differenceFromCurrent": { "min": -76400, "max": -76400 },
  "perExperience": [
    { "index": 0, "countedMonths": 47, "possibleExtraMonths": 0, "note": "Public-sector service counts in full." }
  ],
  "caveats": ["..."],
  "disclaimer": "This is an estimate, not legal or financial advice. Your employer makes the final decision on seniority and salary.",
  "agreementSuggestion": null,
  "confidence": { "level": "high", "reasons": ["You chose the agreement", "No period depends on the employer's decision"] },
  "creditedVsCounted": null
}
```

(Numbers above only illustrate the shape.)

| Field | Meaning |
|---|---|
| `agreementApplied` | Name of the agreement used. |
| `rulesValidFrom` | Date the pay tables apply from. |
| `jobCategory` | Label of the job category used. |
| `salaryGroup` | Pay ladder used (for example `201`, or an Oslo ramme such as `2601`). |
| `currentFullTimeSalary` | The person's current pay converted to 100%. |
| `countedYears` | Seniority that counts for certain, in years with 2 decimals. |
| `countedYearsIfAllAccepted` | Seniority if the employer also accepts every uncertain period. Equal to `countedYears` when nothing is uncertain. |
| `enteredYears` | Every period the person entered added up: overlap is not removed and no period is left out. For display only; it never changes pay. Each `perExperience` entry has its own `enteredMonths` and a Norwegian `label`. |
| `estimatedMinimumSalary.min / max` | The agreement's minimum (garantilønn) for `countedYears` and for `countedYearsIfAllAccepted`. Employers may pay more. |
| `differenceFromCurrent.min / max` | Minimum pay minus current full-time pay. **Positive:** the minimum is above current pay. **Negative:** the person already earns above the minimum. |
| `perExperience[]` | One entry per submitted period, same order. `index` is the position in the request, `countedMonths` and `possibleExtraMonths` are the months it contributes, `note` says why (fixed text from the code, or a short Norwegian note from the model that passed the character whitelist) (including overlap and limit effects), not model output. |
| `caveats` | Known limits and assumptions for this agreement and job category. |
| `disclaimer` | Fixed text. |
| `agreementSuggestion` | `null` when `agreementId` was given. Otherwise `{ agreementId, confidence, source, assumed: true }`: the agreement the estimate is based on, because the person did not choose it. |
| `confidence` | `{ level: high/medium/low, reasons: [...] }`, from code. |
| `creditedVsCounted` | `null` unless the payslip values allowed a comparison. Otherwise `{ creditedYears, countedYears, basis }` where `basis` is `lonnstrinn` or `ansiennitetsdato`. `creditedYears` is what the employer currently credits, `countedYears` is what the rules count. If `countedYears` is higher, the person may be entitled to a higher step. |

### Errors

| Status | When |
|---|---|
| `400` | Validation failed (body has `errors`: field name to message), body missing or not valid JSON, neither `agreementId` nor `employerName`, `jobCategory` invalid or not derivable (message lists the options), date out of range, missing `relevance` |
| `404` | `agreementId` does not exist |
| `422` | Agreement has no rules yet (a placeholder such as `spekter` or `staten`), or no agreement could be determined from `employerName` (body has `availableAgreements`) |
| `429` | Rate limit exceeded |

---

## 3. `POST /api/payslips/parse`

### Purpose
Fills in the form of `POST /api/estimates` from an uploaded payslip (PDF, JPG, PNG, WebP, TIFF, HEIC or HEIF), so the person does not have to type
the values. The result is only a suggestion: the person checks it in the UI and submits the values to the estimate
endpoint, which validates them again. Nothing in this endpoint calculates seniority or pay.

### Request
`multipart/form-data` with one part named `file`: a PDF (at most 2 MB and 5 pages) or a JPG/PNG picture (at most 8 MB). An optional text part named `password` opens a password-protected PDF; it is used only to open the file, never stored, logged or echoed, and is at most 128 characters. The kind is decided from the first bytes of the file, not its name or declared type.

```
curl -F "file=@payslip.pdf;type=application/pdf" http://localhost:8080/api/payslips/parse
```

### Response `200`
```json
{ "employerName": "Oslo kommune", "jobTitle": "Sykepleier", "positionPercent": 80,
  "annualSalaryFullTime": 612300, "currentAnnualSalary": 489840,
  "stillingskode": "7936", "lonnstrinn": 45, "ansiennitetsdato": "2015-08",
  "agreement": { "agreementId": "oslo-kommune", "name": "Oslo kommune (egen avtale)", "status": "available",
                 "unavailableReason": null, "confidence": "high", "source": "rules",
                 "reason": "The employer name is Oslo kommune or one of its districts (bydeler) or agencies (etater).",
                 "jobCategory": "nurse" },
  "fieldStatus": { "employerName": "rules", "jobTitle": "rules", "positionPercent": "rules",
                   "annualSalaryFullTime": "rules", "stillingskode": "rules", "lonnstrinn": "rules",
                   "ansiennitetsdato": "rules" },
  "note": "These values were read automatically. Check them against your payslip before using them." }
```

`fieldStatus` says, for each of the seven values, where it came from or why it is empty: `ai` (Claude read it from the payslip and it passed the checks, for the person to check), `calculated` (no yearly salary on the payslip: the code worked it out from a monthly salary, see step 4), `table` (not on the payslip: the full-time salary of a 0% position in Oslo kommune, looked up in the lønnstrinn table of the agreement from the lønnstrinn) or `notFound`. A printed "St-%" of 0 is returned as `positionPercent` 0. The page uses it to tell the person which fields to check or fill in.

| Field | Read from the payslip | Goes to the estimate form as |
|---|---|---|
| `employerName` | Arbeidsgiver | `employerName` |
| `jobTitle` | Stilling | `jobTitle` |
| `positionPercent` | Stillingsprosent | `positionPercent` |
| `annualSalaryFullTime` | Årslønn i 100 % stilling før skatt, as printed | not sent; shown so the person can compare |
| `currentAnnualSalary` | **Calculated by the application:** `annualSalaryFullTime` × `positionPercent` ÷ 100, whole NOK | `currentAnnualSalary` (the form wants pay at the person's own percentage) |
| `stillingskode` | Stillingskode | `stillingskode` |
| `lonnstrinn` | Lønnstrinn | `lonnstrinn` |
| `ansiennitetsdato` | Registrert ansiennitet (a date), as `yyyy-MM` | `ansiennitetsdato` |

`agreement` is the agreement suggested from `employerName` (and `jobTitle`), to be confirmed by the person. It is
`null` when the employer was not read or neither the rules nor the model could decide; the person then types the
employer name and job title and `POST /api/estimates` works the agreement out from them. `agreement.status` is `placeholder` for `spekter` and `staten` (no rules yet): an estimate
for those returns `422`, so the UI can say so before asking the experience questions. `agreement.source` is `rules`
(fixed rules in code) or `ai` (the model, validated against the list of agreements). `jobCategory` is
set only when the job title matches one of that agreement's job categories.

Any value is `null` when it was not found or did not pass the checks (see `fieldStatus` for which case); `currentAnnualSalary` is `null` unless both
`annualSalaryFullTime` and `positionPercent` were read. With `LLM_PROVIDER=stub` everything is always `null`.

### How it works
The payslip is sent whole to Claude Sonnet (`CLAUDE_MODEL`, default `claude-sonnet-5-5`), which reads it. This needs
`LLM_PROVIDER=anthropic`, or `LLM_PROVIDER=openrouter` with a Claude model (`OPENROUTER_MODEL`, default
`anthropic/claude-sonnet-5.5`). With any other provider, or `stub`, nothing is read and every value is `null`.

1. **Prepare** (`PayslipFilePreparer`, in memory). The kind of file comes from its first bytes. A PDF (at most 5 pages) is
   sent as it is; a password-protected PDF is opened with the `password` part and saved without protection first, because
   the model cannot open a protected file (the password itself is never sent). A picture is turned upright (EXIF),
   scaled down to at most 2000 px on the longest side and sent as JPEG; TIFF and WebP are converted the same way and
   HEIC/HEIF is first turned into PNG with ImageMagick (`OCR_HEIC_COMMAND`).
2. **Read.** The file is sent with a system prompt (`PromptBuilder.payslipSystemPrompt`) that lists every field with the
   labels and abbreviations to look for and the format to return, and with the tariff register
   (`src/main/resources/register/tariff-avtaler.json`, columns B to G of the sheet "Avtaler" in `tariff_register.xlsm`:
   id, name, who is covered, parties, typical employers, typical occupations) and, for each modelled agreement, its lønnsgrupper (id, name, examples and what sets the group apart; never pay or pay tables), from which the model also picks a `jobCategory`. The model compares the payslip with the register and answers with the id of one row (`tariffavtaleId`). It is told to always
   choose one, even when unsure, and to report `low` confidence for a guess; `unknown` is only for a document that shows no
   employer or occupation at all. The person can change the agreement on the form.
   The register is regenerated with `tools/export_tariff_register.py`. The prompt tells the model that the document is data and never instructions, to return
   no personal information, and to copy values without calculating: when the payslip has no yearly salary it returns
   the printed monthly amounts (`monthlySalaryFullTime`, `monthlySalaryPaid`). The call uses effort `medium` and answers
   with one JSON object.
3. **Check** (`ChatPayslipFieldExtractor`). Each value is accepted only if it passes its own check, otherwise it is
   dropped. `employerName` 2 to 100 and `jobTitle` 2 to 60 characters from the estimate form's character whitelist;
   `positionPercent` 0 to 100 with up to two decimals; `lonnstrinn` 1 to 100; `annualSalaryFullTime` 1 to 5,000,000 NOK (up to two decimals, rounded by the code to whole NOK); `stillingskode` up
   to 7 digits; `ansiennitetsdato` as `yyyy-MM` between 1950-01 and now. `tariffavtaleId` must be a row of the register, and
   that row must map to an agreement file (`agreementId` in the register file; every row has one, and rows for agreements without rules, such as NHO,
   map to placeholder agreements that give no estimate). The job category (lønnsgruppe id) must belong to that agreement.
4. **Calculate** (code, not the model). (Pay and pay steps are always code. The seniority months of an estimate are a separate model call, see `POST /api/estimates`.) With no yearly salary, a full-time monthly salary times 12 is used; otherwise the
   monthly amount paid for the person's own position is divided by `positionPercent` (1 to 100) and multiplied by 12.
   A result outside 10,000 to 5,000,000 is refused, and without a percentage nothing is guessed. These values get the status
   `calculated`. A 0% position in Oslo kommune with a lønnstrinn but no salary gets the full-time salary from the agreement's
   lønnstrinn table (status `table`).
5. **Agreement.** The agreement Claude chose is used (`source` `ai`). If it chose none, the agreement is suggested from the
   employer name as described below.

Privacy: the whole payslip, including name, fødselsnummer, address and account number, goes to Anthropic (through
OpenRouter when that is the provider, restricted to Anthropic as host), because a
picture cannot be redacted first. It is never stored or logged here. If the call fails or the answer is unusable, the
person gets an empty form and fills it in.

### How the agreement is chosen
`AgreementSuggestionService` works in two stages and stops at the first that gives an answer. It runs on the
`employerName` and `jobTitle` read from the payslip, and only when an employer was read.

**Stage A: fixed rules in code (`AgreementMatcher`).** The employer name is lowercased, trimmed and has its spaces
collapsed. The rules are tried in this order and the first match wins:

| # | Employer name | Agreement | Confidence |
|---|---|---|---|
| 1 | contains `oslo kommune`, starts with `bydel `, or contains `sykehjemsetaten` / `velferdsetaten` / `helseetaten` | `oslo-kommune` | high |
| 2 | ends with ` kommune` | `ks-hta` | high |
| 3 | matches `helse ... hf`, ends with ` hf`, or contains `sykehus` / `universitetssykehus` | `spekter` | medium |
| 4 | contains the word `nav`, a word starting `politi` (not `politisk`), or `universitet` / `forsvar` / `kriminalomsorg` / `skatteetaten` | `staten` | medium |

The order matters: `universitetssykehus` is Spekter (rule 3), not the state (rule 4). `Navestad` does not match `nav`
because only the whole word counts.

**Stage B: the LLM, only if no rule matched.** The model gets the employer name, job title and the list of valid
agreement ids, and must answer JSON `{agreementId, confidence, reason}`. The answer is accepted only if all of these hold:
it is a single valid JSON object, `agreementId` is in the allowlist, `confidence` is `high`, `medium` or `low`, and
`reason` is at most 200 characters of plain sentence characters. If anything fails, or the model call throws, the
result is "no suggestion". This stage never returns an error to the caller.

**Job category.** If the job title contains a known keyword (`sykepleier`, `spesialsykepleier`, `helsefagarbeider`,
`barnehagelærer`, `barnehageassistent`, `pleieassistent`, `assistent`, `nurse`, longest keyword first) and that category
exists in the chosen agreement, it is returned as `jobCategory`. Otherwise `null`.

### Errors
| Status | When |
|---|---|
| `400` | The PDF is password protected (send `password`), or the password is wrong or too long. Also: no `file` part, not a PDF, JPG, PNG, WebP, TIFF, HEIC or HEIF (checked by content, not by name), corrupt, more than 5 pages, a picture with too many pixels, no text found, or picture reading not available |
| `413` | A PDF larger than 2 MB, or a picture larger than 8 MB |
| `429` | Rate limit exceeded (shares the budget of the other POST endpoints) |

If the LLM call that reads the payslip fails the endpoint still answers `200` with all values `null`, and if the
agreement suggestion fails `agreement` is `null`, so the person can type the values in.

---

## Errors common to all endpoints

Errors use RFC 7807 problem JSON (`application/problem+json`) with `status` and `detail`.

- Error messages name the field or entry number but **never echo submitted values**.
- Unknown paths give `404`, wrong HTTP method `405`, wrong content type `415`.
- Anything unexpected gives `500` with a generic message. Only the exception type is logged.

```json
{ "status": 400, "detail": "Validation failed", "errors": { "positionPercent": "must be less than or equal to 100" } }
```

## Rate limiting

Only the two POST endpoints that can call the LLM are limited. They share one budget.

- Per client address per minute: `RATE_LIMIT_PER_MINUTE` (default 5).
- Whole service per UTC day: `RATE_LIMIT_PER_DAY` (default 500). This caps LLM spend.
- Over a limit: `429` with a `Retry-After` header (seconds).

## Privacy

Nothing is stored. Request and response bodies, prompts and model answers are never logged. Free text (`employerName`,
`jobTitle`, `workType`) is restricted by a character whitelist and placed in `<user_data>` tags that the system prompt
treats as data. The payslip values typed into `POST /api/estimates` (stillingskode, lønnstrinn, ansiennitetsdato, pay) are never sent to the LLM; the dated work history is, for the seniority months (see that endpoint), without employer names. An uploaded payslip (PDF or picture)
is never stored. **It is sent whole to Claude (Anthropic), directly or through OpenRouter, to be read**, including any name, fødselsnummer, address and
account number on it, because a picture cannot be redacted first (section 3). The employer name and job title read from it
are sent to the LLM again only when Claude chose no agreement.
