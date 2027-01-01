# Why Tariff Helper is built this way

This page is for business readers. It explains three design choices and the reasons behind them.
No technical knowledge is needed.

In short:

| Choice | What we do | What we avoid |
|---|---|---|
| Who calculates the salary? | Our own program, using fixed pay tables. The AI only helps to count the months of seniority, and the program checks its answer | Asking an AI to work out the salary |
| Salary slip | Person uploads it (owner decision); the program checks every value read | Trusting what the AI read without checking |
| Agreement rules | Stored in our project, with sources | Asking an AI to search for them each time |

---

## 1. Why the AI does not decide the salary

**What happens today**

1. The person enters their work history.
2. An AI is given the work history and the seniority rules of the agreement, and decides how many months of each
   period count. Our program checks the answer (never more months than entered, a month is never counted twice).
   If the AI gives no usable answer, our program counts the months itself.
3. Our program looks up the minimum pay in the official pay table. The AI never sees or produces a salary figure.

**Why we do it this way**

- **The answer must be correct, and it must be the same every time.**
  The same input always gives the same result. An AI can give a slightly different answer each time
  it is asked, and it can sound sure of itself while being wrong.
- **People may act on the number.** Someone might ask their employer for a raise based on it.
  A wrong figure that sounds convincing is worse than no figure.
- **We can check it.** Every pay figure in our tables is tested against the published agreement.
  We cannot test an AI's judgement in the same way.
- **We can explain it.** For every period of work, the result shows how many months counted and why.
  An AI cannot reliably show its working.
- **It is cheaper and faster.** The pay lookup costs nothing to run. The AI is only used to read the payslip,
  to choose the tariffavtale and to assess the months of seniority.

**What the AI is good for here:** reading a payslip, choosing the tariffavtale by comparing the payslip with our
register of agreements, and applying the written seniority rules to a work history. Even then, its tariffavtale
must be one from our own register, its months are checked by the program, and a wrong or missing answer
falls back to the program's own calculation.

---

## 2. Why the payslip is read by an AI, and how we limit the risk

**What changed:** early versions asked the person to type three values from the slip. The owner decided that the
whole payslip (PDF or picture) is now sent to Claude, so the form fills itself in.

**What we do about the risks**

- **A salary slip is very personal.** It holds a name, a national ID number, bank details, tax and pay. It is sent
  unredacted because a picture cannot be masked first. It is held in memory only, never stored and never logged, and
  the privacy page says so.
- **The AI can misread a number.** Every value it returns is checked in code (range, character whitelist, agreement
  and job type from our own files), and the person checks and corrects the form before anything is calculated.
- **Nothing else about the person goes with it.** The work history is not sent with the payslip.
- **Nothing you type is stored.** The app has no database. One business-requested exception: an anonymous line per estimate with the AI's suggestion and the person's final choice of tariffavtale and lønnsgruppe (ids only), so the accuracy can be followed over time.
- **Lønnsgruppe from the register.** The person picks a lønnsgruppe (radio buttons, the AI's pick marked as a suggestion); pay is looked up in the register's "Lønnstabeller" by the code. The tables are never sent to the AI.

---

## 3. Why the agreement rules are stored in our project and not searched by the AI

**What we do:** the rules and pay tables for each agreement are kept in plain files in our project
(`src/main/resources/agreements/`). Each rule has a comment saying which paragraph of the agreement
it comes from. Automated tests check every pay figure against the published table.

**Why we do it this way**

- **An AI can make things up.** If asked to look up a rule or a pay figure, it may give an old
  table, a rule from a different agreement, or something that looks right but does not exist.
- **Pay tables change.** They are updated every year (the current ones are valid from 1 May 2026).
  With our approach a person updates one file, the tests show if anything is off, and the change is
  recorded with a date and an author. An AI would silently use whatever it found that day.
- **Every rule has a source.** When someone asks "where does this come from?", we can point to the
  paragraph. We cannot do that with an AI's search.
- **Experts can review it.** A union or HR specialist can read the file and confirm it is right.
  They cannot review what an AI will decide to say tomorrow.
- **It is predictable and cheap.** No internet search, no extra cost per request, and it keeps
  working if the AI service is down.
- **Safer against manipulation.** Web pages and free-text input can contain hidden instructions
  meant to trick an AI. Fixed files that we control cannot.

**The trade-off.** Someone has to read each agreement and add it to the project. That is why only
two agreements are done so far (KS and Oslo kommune, nurse groups). The state and Spekter return
"not available" rather than a guess. We think an honest "not yet" is better than a number we cannot
stand behind.

---

## The principle behind all three

> **The program calculates the pay. The AI reads and assesses, and the program checks it.**
> Anything that decides money comes from checked rules and pay tables. The AI never produces or changes a salary figure.

The result is a **minimum** pay estimate. Employers may pay more, and the final decision is always
the employer's.

For technical details see the main [README](../README.md) and [API reference](API.md).
