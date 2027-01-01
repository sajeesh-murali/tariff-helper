'use strict';
/*
 * Connects the Lansi intake flow to the Tariff Helper backend (same origin, so no CORS):
 *   GET  /api/agreements        agreements and job categories for the form
 *   GET  /api/config            settings for the page (the booking link)
 *   POST /api/payslips/parse    read a payslip (PDF, JPG, PNG, WebP, TIFF, HEIC or HEIF) into the form (the person checks the values)
 *   POST /api/estimates         the estimate, calculated entirely in code
 *
 * Uses globals from index.html: intake, state, go, render, esc, money, title, intakeProgress, intakeError, invalidateIntake,
 * CUR_YM. Nothing is stored in the browser.
 */

const MAX_PAYSLIP_PDF_BYTES = 2 * 1024 * 1024;
const MAX_PAYSLIP_IMAGE_BYTES = 8 * 1024 * 1024;
/** Time at home with care for children, per child, when the person does not give it (3 years for one child, 6 for two). */
const CARE_YEARS_PER_CHILD = 3;
const PAYSLIP_FIELDS = ['employerName', 'jobTitle', 'positionPercent', 'annualSalaryFullTime', 'stillingskode',
  'lonnstrinn', 'ansiennitetsdato'];

let agreementsApi = [];

function loadAgreements() {
  fetch('/api/agreements')
    .then(r => (r.ok ? r.json() : []))
    .then(list => {
      agreementsApi = Array.isArray(list) ? list : [];
      if (intake.started && state.step === 1) render();
    })
    .catch(() => { agreementsApi = []; });
}

function agreementById(id) {
  return agreementsApi.find(a => a.id === id) || null;
}

/* ---------- small helpers ---------- */

function clearBusy() {
  document.getElementById('busy')?.remove();
}

/**
 * A progress card with a bar and a list of steps, shown while the server works.
 *
 * The server answers with one response when it is done, so it cannot report how far it has got. What the bar shows is
 * therefore honest in two ways: a step marked `upload` follows the real number of bytes sent, and the other steps follow
 * the order the server really works in, with a time estimate (`ms`) for each. The bar eases toward the end of the
 * current step and never reaches 100 % until the answer is in, so it does not stall at "100 %" or run ahead.
 * The card only appears if the work takes longer than a moment, so a fast answer does not flash.
 *
 * @param steps [{label, ms, weight, upload?}]
 * @returns {{upload(fraction), finish(): Promise, close()}}
 */
function showProgress(title, sub, steps) {
  clearBusy();
  const overlay = document.createElement('div');
  overlay.id = 'busy';
  overlay.className = 'prog-overlay';
  overlay.hidden = true;
  overlay.innerHTML = `<div class="prog-card fade">`
    + `<h2 class="prog-title">${esc(title)}</h2><p class="prog-sub">${esc(sub)}</p>`
    + `<div class="prog-track" role="progressbar" aria-label="${esc(title)}" aria-valuemin="0" aria-valuemax="100" aria-valuenow="0">`
    + `<div class="prog-fill"></div></div>`
    + `<div class="prog-meta"><span class="prog-now" role="status" aria-live="polite"></span><span class="prog-pct">0 %</span></div>`
    + `<ol class="prog-steps">${steps.map(s => `<li><span class="dot" aria-hidden="true"></span>${esc(s.label)}</li>`).join('')}</ol>`
    + `</div>`;
  document.body.appendChild(overlay);

  const total = steps.reduce((sum, s) => sum + s.weight, 0);
  const track = overlay.querySelector('.prog-track');
  const fill = overlay.querySelector('.prog-fill');
  const pctText = overlay.querySelector('.prog-pct');
  const nowText = overlay.querySelector('.prog-now');
  const items = [...overlay.querySelectorAll('.prog-steps li')];
  let current = 0;
  let stepStart = Date.now();
  let uploaded = 0;
  let shown = 0;
  let lastLabel = '';
  let finished = false;

  function paint(percent) {
    shown = Math.max(shown, Math.min(100, percent)); // never goes backwards
    const rounded = Math.round(shown);
    fill.style.width = shown + '%';
    pctText.textContent = rounded + ' %';
    track.setAttribute('aria-valuenow', String(rounded));
    items.forEach((li, i) => {
      li.className = finished || i < current ? 'done' : i === current ? 'now' : '';
      li.querySelector('.dot').textContent = finished || i < current ? '✓' : '';
    });
    const label = finished ? 'Ferdig' : steps[current].label;
    if (label !== lastLabel) { nowText.textContent = label; lastLabel = label; }
  }

  function tick() {
    const step = steps[current];
    const elapsed = Date.now() - stepStart;
    if (!step.upload && current < steps.length - 1 && elapsed > step.ms * 1.7) {
      current++;
      stepStart = Date.now();
      return tick();
    }
    const part = step.upload ? uploaded : Math.min(0.95, 1 - Math.exp(-elapsed / step.ms));
    const before = steps.slice(0, current).reduce((sum, s) => sum + s.weight, 0);
    // stay under 97 % until the answer is in
    paint(Math.min(97, (before + step.weight * part) / total * 100));
  }

  const timer = setInterval(tick, 150);
  const reveal = setTimeout(() => { overlay.hidden = false; tick(); }, 250);

  function stop() {
    clearInterval(timer);
    clearTimeout(reveal);
  }

  return {
    /** The real share of the file sent so far (0 to 1). Moves on to the next step when all of it is sent. */
    upload(fraction) {
      if (!steps[current].upload) return;
      uploaded = Math.min(1, fraction);
      if (uploaded >= 1 && current < steps.length - 1) {
        current++;
        stepStart = Date.now();
      }
    },
    /** The answer is in: fill the bar, then take the card away. Resolves when it is gone. */
    finish() {
      stop();
      if (overlay.hidden) { overlay.remove(); return Promise.resolve(); }
      finished = true;
      paint(100);
      return new Promise(resolve => setTimeout(() => { overlay.remove(); resolve(); }, 380));
    },
    /** Something went wrong: take the card away at once. */
    close() {
      stop();
      overlay.remove();
    }
  };
}

/** POST with the real upload progress (fetch cannot report it). Same result shape as callApi. */
function postWithProgress(url, form, onUpload, timeoutMs) {
  return new Promise(resolve => {
    const xhr = new XMLHttpRequest();
    xhr.open('POST', url);
    xhr.timeout = timeoutMs;
    xhr.upload.onprogress = e => { if (e.lengthComputable && e.total > 0) onUpload(e.loaded / e.total); };
    xhr.upload.onload = () => onUpload(1);
    xhr.onload = () => {
      let data = null;
      try { data = JSON.parse(xhr.responseText); } catch (e) { data = null; }
      resolve({ ok: xhr.status >= 200 && xhr.status < 300, status: xhr.status, data });
    };
    xhr.onerror = xhr.ontimeout = xhr.onabort = () => resolve({ ok: false, status: 0, data: null });
    xhr.send(form);
  });
}

async function callApi(url, options, timeoutMs = 90000) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const res = await fetch(url, { ...options, signal: controller.signal });
    let data = null;
    try { data = await res.json(); } catch (e) { data = null; }
    return { ok: res.ok, status: res.status, data };
  } catch (e) {
    return { ok: false, status: 0, data: null };
  } finally {
    clearTimeout(timer);
  }
}

function errorText(res) {
  if (res.status === 0) return 'Vi fikk ikke kontakt med tjenesten. Sjekk nettforbindelsen og prøv igjen.';
  if (res.status === 429) return 'For mange forespørsler akkurat nå. Vent et minutt og prøv igjen.';
  if (res.status === 502 || res.status === 503) return 'Tjenesten er midlertidig utilgjengelig. Prøv igjen senere.';
  if (res.status === 400 && res.data) {
    const fields = res.data.errors && typeof res.data.errors === 'object'
      ? Object.entries(res.data.errors).map(([k, v]) => `${k}: ${v}`).join('; ') : '';
    return 'Opplysningene kunne ikke brukes: ' + (fields || res.data.detail || 'ugyldig forespørsel') + '.';
  }
  return 'Noe gikk galt. Prøv igjen senere.';
}

/* ---------- step 1: payslip upload ---------- */

function startIntake(manual = false) {
  intake = freshIntake();
  intake.started = true;
  intake.manual = manual;
  go(1);
}

function pickPayslip() {
  const input = document.createElement('input');
  input.type = 'file';
  input.accept = 'application/pdf,.pdf,image/jpeg,image/png,image/webp,image/tiff,image/heic,image/heif,.jpg,.jpeg,.png,.webp,.tif,.tiff,.heic,.heif';
  input.onchange = () => { if (input.files[0]) uploadPayslip(input.files[0]); };
  input.click();
}

/** The Norwegian reason shown when the server could not read the payslip (the API detail is English). */
function payslipErrorText(res) {
  const detail = String(res.data?.detail || '');
  if (/not available on this server/i.test(detail)) return 'iPhone-bilder (HEIC) kan ikke leses akkurat nå. Last opp en PDF, JPG eller PNG, eller fyll inn selv.';
  if (/no text was found/i.test(detail)) return 'Vi fant ingen tekst i bildet. Prøv et skarpere bilde, eller fyll inn selv.';
  if (/too long|busy/i.test(detail)) return 'Det tok for lang tid å lese bildet. Prøv igjen, eller fyll inn selv.';
  if (/too large/i.test(detail)) return 'Bildet er for stort. Bruk et mindre bilde, eller fyll inn selv.';
  if (/password is wrong/i.test(detail)) return 'Passordet var feil. Prøv igjen, eller fyll inn selv.';
  if (/must be a PDF/i.test(detail)) return 'Lønnsslippen må være en PDF, JPG, PNG, WebP, TIFF, HEIC eller HEIF. Du kan også fylle inn selv.';
  return 'Vi kunne ikke lese lønnsslippen. Fyll inn selv.';
}

async function uploadPayslip(file, password) {
  intake = freshIntake();
  intake.started = true;
  // An upload that fails or finds nothing must not look as if 100 % was read from the payslip.
  intake.percent = '';
  const isPdf = /\.pdf$/i.test(file.name) || file.type === 'application/pdf';
  const isImage = /\.(jpe?g|png|webp|tiff?|heic|heif)$/i.test(file.name)
    || /^image\/(jpeg|png|webp|tiff|heic|heif)$/.test(file.type);
  if (!isPdf && !isImage) {
    intake.manual = true;
    intake.error = 'Lønnsslippen må være en PDF, JPG, PNG, WebP, TIFF, HEIC eller HEIF. Du kan også fylle inn selv.';
    go(1);
    return;
  }
  if (file.size > (isPdf ? MAX_PAYSLIP_PDF_BYTES : MAX_PAYSLIP_IMAGE_BYTES)) {
    intake.manual = true;
    intake.error = isPdf
      ? 'Filen er for stor (maks 2 MB for PDF). Du kan også fylle inn selv.'
      : 'Bildet er for stort (maks 8 MB). Du kan også fylle inn selv.';
    go(1);
    return;
  }
  const progress = isPdf
    ? showProgress('Leser lønnsslippen', 'Lønnsslippen sendes til KI for å bli lest og lagres ikke.', [
      { label: 'Laster opp filen', weight: 10, upload: true },
      { label: 'KI leser lønnsslippen', weight: 70, ms: 12000 },
      { label: 'Sjekker verdiene', weight: 20, ms: 1500 }])
    : showProgress('Leser bildet av lønnsslippen', 'Dette kan ta opptil et halvt minutt. Bildet sendes til KI og lagres ikke.', [
      { label: 'Laster opp bildet', weight: 10, upload: true },
      { label: 'KI leser bildet', weight: 75, ms: 15000 },
      { label: 'Sjekker verdiene', weight: 15, ms: 1500 }]);
  const form = new FormData();
  form.append('file', file);
  if (password) form.append('password', password);
  const res = await postWithProgress('/api/payslips/parse', form, f => progress.upload(f), 150000);
  if (res.ok) await progress.finish(); else progress.close();
  if (res.status === 400 && /password protected|password is wrong/i.test(String(res.data?.detail || ''))) {
    askPayslipPassword(file, /password is wrong/i.test(String(res.data.detail)));
    return;
  }
  if (res.ok && res.data && !PAYSLIP_FIELDS.some(k => res.data[k] != null)) {
    intake.manual = true;
    intake.error = isPdf
      ? 'Vi leste lønnsslippen, men fant ikke stilling, lønn eller ansiennitet på den. Mange lønnsslipper viser ikke dette. Fyll inn selv.'
      : 'Vi fant ingen opplysninger i bildet. Ta bildet rett ovenfra med godt lys og hele siden med, eller fyll inn selv.';
  } else if (res.ok && res.data) {
    applyPayslip(res.data);
  } else {
    intake.manual = true;
    intake.error = res.status === 400 && res.data?.detail
      ? payslipErrorText(res)
      : res.status === 413
        ? 'Filen er for stor. Du kan også fylle inn selv.'
        : errorText(res) + ' Du kan fylle inn selv.';
  }
  go(1);
}

/**
 * A protected PDF: ask for its password in a small dialog and send it with the file. The password lives only in this
 * function and the one request; it is not kept in the page state, in storage or in the address bar.
 */
function askPayslipPassword(file, wrong) {
  document.getElementById('payslip-password')?.remove();
  const dialog = document.createElement('dialog');
  dialog.id = 'payslip-password';
  dialog.innerHTML = '<form method="dialog" style="display:grid;gap:12px;max-width:420px">'
    + '<h2 style="margin:0">Lønnsslippen er passordbeskyttet</h2>'
    + (wrong ? '<div class="notice error" role="alert">Passordet var feil. Prøv igjen.</div>' : '')
    + '<p class="small" style="margin:0">Skriv inn passordet til PDF-filen. Du får det vanligvis fra arbeidsgiveren din eller '
    + 'lønnssystemet. Passordet brukes bare til å åpne filen nå og lagres ikke.</p>'
    + '<label for="payslip-password-input" style="margin:0">Passord</label>'
    + '<input id="payslip-password-input" type="password" autocomplete="off" maxlength="128">'
    + '<div class="actions"><button class="btn" value="open">Åpne lønnsslippen</button>'
    + '<button class="textbtn" type="button" value="cancel">Fyll inn selv</button></div></form>';
  document.body.appendChild(dialog);
  const input = dialog.querySelector('input');
  const finish = () => { input.value = ''; dialog.close(); dialog.remove(); };
  dialog.querySelector('form').addEventListener('submit', e => {
    e.preventDefault();
    const value = input.value;
    finish();
    if (value) uploadPayslip(file, value);
  });
  dialog.querySelector('button[type=button]').addEventListener('click', () => {
    finish();
    intake = freshIntake();
    intake.started = true;
    intake.manual = true;
    go(1);
  });
  dialog.showModal();
  input.focus();
}

function applyPayslip(p) {
  intake.fieldStatus = p.fieldStatus || {};
  intake.employer = p.employerName || '';
  intake.job = p.jobTitle || '';
  // A percentage that was not found stays empty: a made-up 100 would give a wrong estimate without the person noticing.
  intake.percent = p.positionPercent != null ? String(p.positionPercent).replace('.', ',') : '';
  intake.salary = p.annualSalaryFullTime != null ? String(p.annualSalaryFullTime) : '';
  intake.ansiennitetsdato = p.ansiennitetsdato || '';
  intake.stillingskode = p.stillingskode || '';
  intake.lonnstrinn = p.lonnstrinn != null ? String(p.lonnstrinn) : '';
  if (p.agreement) {
    intake.agreementId = p.agreement.agreementId;
    intake.jobCategory = p.agreement.jobCategory || '';
    // What the AI suggested, kept so the radio button can say "Vårt forslag" and the server can compare it with the final choice.
    intake.aiJobCategory = p.agreement.jobCategory || '';
    // Remembered so the form can say the choice is a guess, for as long as the person has not changed it.
    intake.aiAgreementId = p.agreement.agreementId;
    intake.aiAgreementConfidence = String(p.agreement.confidence || '').toLowerCase();
  }
  intake.fromPayslip = true;
}

/* ---------- step 1: the form the person checks ---------- */

function setAgreement(id) {
  intake.agreementId = id;
  const ag = agreementById(id);
  if (!ag || !ag.jobCategories.some(c => c.id === intake.jobCategory)) intake.jobCategory = '';
  intake.confirmed = false;
  invalidateIntake();
  render();
}

function agreementSelect() {
  const options = agreementsApi.map(a => `<option value="${esc(a.id)}" ${intake.agreementId === a.id ? 'selected' : ''}>`
    + `${esc(a.name)}${a.status === 'placeholder' ? ' (ingen beregning ennå)' : ''}</option>`).join('');
  const guessed = intake.agreementId && intake.agreementId === intake.aiAgreementId
    && intake.aiAgreementConfidence && intake.aiAgreementConfidence !== 'high';
  const note = guessed
    ? `<p class="small">KI valgte denne tariffavtalen ut fra lønnsslippen, men er ikke sikker. Sjekk at den stemmer, og endre den hvis ikke.</p>`
    : '';
  return `<div><label for="intake-agreement">Tariffavtale</label><select id="intake-agreement" `
    + `onchange="setAgreement(this.value)"><option value="">Velg tariffavtale</option>${options}</select>${note}</div>`;
}

/** The word for the chosen group on the result page: Lønnsgruppe for register agreements, Stilling for Oslo kommune. */
function jobKindLabel() {
  const ag = agreementById(intake.agreementId);
  return ag && ag.usesLonnsgrupper ? 'Lønnsgruppe' : 'Stilling';
}

/** Lønnsgruppe: one radio button per group of the chosen agreement, with example occupations in small grey text when the register has them. */
function lonnsgruppeRadios(ag) {
  const radios = ag.jobCategories.map(c => {
    const suggested = intake.aiJobCategory === c.id && intake.agreementId === intake.aiAgreementId
      ? '<span class="suggested">Vårt forslag</span>' : '';
    const examples = c.examples ? `<span class="examples">${esc(c.examples)}</span>` : '';
    return `<label class="option"><input type="radio" name="intake-lonnsgruppe" value="${esc(c.id)}" `
      + `${intake.jobCategory === c.id ? 'checked' : ''} onchange="intakeField('jobCategory',this.value)">`
      + `<span><b>${esc(c.label)}${suggested}</b>${examples}</span></label>`;
  }).join('');
  return `<fieldset class="lonnsgruppe"><legend>Lønnsgruppe</legend>`
    + `<p class="small">Velg gruppen som passer best til stillingen din.</p>${radios}</fieldset>`;
}

function jobCategorySelect() {
  const ag = agreementById(intake.agreementId);
  if (!ag || !ag.jobCategories.length) return '';
  if (ag.usesLonnsgrupper) return lonnsgruppeRadios(ag);
  const options = ag.jobCategories.map(c => `<option value="${esc(c.id)}" ${intake.jobCategory === c.id ? 'selected' : ''}>`
    + `${esc(c.label)}</option>`).join('');
  return `<div><label for="intake-jobCategory">Stillingstype</label><select id="intake-jobCategory" `
    + `onchange="intakeField('jobCategory',this.value)"><option value="">Velg stilling</option>${options}</select></div>`;
}

/** The form field names and the names the server uses in fieldStatus. */
const STATUS_KEY = {employer: 'employerName', job: 'jobTitle', salary: 'annualSalaryFullTime', percent: 'positionPercent',
  ansiennitetsdato: 'ansiennitetsdato', lonnstrinn: 'lonnstrinn', stillingskode: 'stillingskode'};

/** A short note under a field that says whether the payslip gave the value, and if not, why it is empty. */
function fieldHint(k, optional = false) {
  if (!intake.fromPayslip || intake.manual) return '';
  const status = (intake.fieldStatus || {})[STATUS_KEY[k]];
  if (status === 'confirmed') return '<span class="small">Funnet og bekreftet to ganger</span>';
  if (status === 'disagree') return '<span class="small"><b>Sjekk denne:</b> vi leste den ulikt to ganger. Se lønnsslippen.</span>';
  if (status === 'rules' || status === 'ai') return '<span class="small">Funnet på lønnsslippen</span>';
  if (status === 'calculated') return '<span class="small">Regnet ut fra månedslønnen på lønnsslippen ganger 12. Sjekk at det stemmer.</span>';
  if (status === 'table') return '<span class="small">Hentet fra Oslo kommunes lønnstabell ut fra lønnstrinnet, siden lønnsslippen ikke har årslønn. Sjekk at det stemmer.</span>';
  const ask = optional ? '' : ' Fyll inn selv.';
  if (status === 'notPrinted') return `<span class="small">Står ikke på denne lønnsslippen.${ask}</span>`;
  if (status === 'notFound') return `<span class="small">Fant vi ikke.${ask}</span>`;
  return '';
}

function missingSummary() {
  if (!intake.fromPayslip || intake.manual) return '';
  const statuses = Object.values(intake.fieldStatus || {});
  const found = statuses.filter(s => ['confirmed', 'disagree', 'rules', 'ai', 'table', 'calculated'].includes(s)).length;
  const check = statuses.filter(s => s === 'disagree').length;
  if (!statuses.length || (found === statuses.length && !check)) return '';
  return (found < statuses.length
      ? ` Vi fant ${found} av ${statuses.length} opplysninger. Det som mangler må du fylle inn selv.` : '')
    + (check ? ` Sjekk ekstra nøye feltene merket «Sjekk denne».` : '');
}

function intakeConfirm() {
  const field = (k, label, type, extra = '', required = false, optional = false) => `<div><label for="intake-${k}">${label}</label>`
    + `<input id="intake-${k}" type="${type}" value="${esc(intake[k])}" ${extra} ${required ? 'required' : ''} `
    + `oninput="intakeField('${k}',this.value)">${fieldHint(k, optional)}</div>`;
  const lead = intake.manual
    ? 'Fyll inn det du vet. Årslønn og stillingsprosent trengs for å regne ut et anslag.'
    : 'Vi har lest disse opplysningene automatisk fra lønnsslippen. Sjekk dem mot lønnsslippen din og rett det som er feil.'
      + missingSummary();
  return intakeProgress(1) + `<section class="intake-work">${title(intake.manual ? 'Fyll inn selv' : 'Fra lønnsslippen din',
    'Stemmer opplysningene?', lead)}<form onsubmit="event.preventDefault();confirmIntake()" class="card">`
    + `<div class="fieldgrid">`
    + field('employer', 'Arbeidsgiver (valgfritt)', 'text', 'maxlength="100"', false, true)
    + field('job', 'Stilling (valgfritt)', 'text', 'maxlength="60"', false, true)
    + field('salary', 'Årslønn i 100 % stilling, før skatt (kan stå tom hvis stillingsprosent er 0)', 'number', 'min="1" max="5000000" step="any"')
    + field('percent', 'Stillingsprosent (0 hvis du er tilkallingsvikar uten fast stilling)', 'text', 'maxlength="6" inputmode="decimal"', true)
    + agreementSelect()
    + jobCategorySelect()
    + field('ansiennitetsdato', 'Ansiennitetsdato på lønnsslippen (valgfritt)', 'month', `min="1950-01" max="${CUR_YM}"`)
    + field('lonnstrinn', 'Lønnstrinn (valgfritt)', 'number', 'min="1" max="100" step="1"')
    + field('stillingskode', 'Stillingskode (valgfritt)', 'text', 'maxlength="7" inputmode="numeric"')
    + `</div><p class="small">Ansiennitetsdato, lønnstrinn og stillingskode brukes bare til å sammenligne med det vi regner ut. `
    + `De sendes aldri til KI. Er du usikker på hvilken avtale som gjelder, spør arbeidsgiveren eller tillitsvalgt. `
    + `Sjekk at tariffavtalen stemmer, særlig for private barnehager, og endre den ved behov.</p>${intakeError()}`
    + `<div class="actions"><button type="submit" class="btn">Bekreft og gå videre</button>`
    + `<button type="button" class="textbtn" onclick="go(0)">Til forsiden</button></div></form></section>`;
}

/** The position percentage as a number, written with a comma or a point and up to two decimals; NaN otherwise. */
function percentValue(v) {
  const text = String(v).trim();
  return /^\d{1,3}([.,]\d{1,2})?$/.test(text) ? Number(text.replace(',', '.')) : NaN;
}

function confirmIntake() {
  intake.error = '';
  const ag = agreementById(intake.agreementId);
  const pct = percentValue(intake.percent);
  const salary = Number(intake.salary);
  const sent = (v) => String(v).trim();
  if (ag && ag.status === 'placeholder') {
    intake.error = 'For denne avtalen kan vi ikke gi et anslag ennå. ' + (ag.unavailableReason || '');
  } else if (!ag) {
    intake.error = 'Velg tariffavtale.';
  } else if (ag.jobCategories.length && !intake.jobCategory) {
    intake.error = ag.usesLonnsgrupper ? 'Velg lønnsgruppe.' : 'Velg stillingstype.';
  } else if (Number.isNaN(pct) || pct > 100) {
    intake.error = 'Stillingsprosent må være et tall mellom 0 og 100, med høyst to desimaler.';
  } else if (pct > 0 && (intake.salary === '' || !Number.isFinite(salary) || salary <= 0 || salary > 5000000)) {
    intake.error = 'Oppgi årslønn i 100 % stilling (et positivt beløp).';
  } else if (intake.ansiennitetsdato && !(validMonth(intake.ansiennitetsdato) && intake.ansiennitetsdato >= '1950-01')) {
    intake.error = 'Ansiennitetsdato må være en måned mellom januar 1950 og nå.';
  } else if (intake.lonnstrinn !== '' && !(Number.isInteger(Number(intake.lonnstrinn)) && Number(intake.lonnstrinn) >= 1 && Number(intake.lonnstrinn) <= 100)) {
    intake.error = 'Lønnstrinn må være et heltall mellom 1 og 100.';
  } else if (intake.stillingskode && !/^\d{1,7}$/.test(intake.stillingskode)) {
    intake.error = 'Stillingskode kan bare være opptil 6 siffer.';
  }
  if (intake.error) { render(); return; }
  intake.confirmed = true;
  go(2);
}

/* ---------- step 2: the six screening questions ---------- */

/*
 * The answers are total time without dates (years + months), each with "this is an estimate". They are sent as
 * `screening` to POST /api/estimates, which turns them into periods and applies the agreement's rules.
 * The current job is part of question 1, so no dated periods are sent.
 */

function freshScreen() {
  const time = () => ({ y: '', m: '', approx: true });
  return {
    norway: { ...time(), own: false, ownY: '', ownM: '' },
    abroad: { ...time(), own: false, ownY: '', ownM: '' },
    aupair: { has: '', ...time() },
    military: { has: '', ...time(), country: 'NO' },
    children: { has: '', count: '', edited: false, ...time() },
    otherHome: { has: '', type: 'care_work', ...time() },
    overlap: ''
  };
}

function S() {
  if (!intake.screen) intake.screen = freshScreen();
  return intake.screen;
}

function scr(key, field, value) {
  invalidateIntake();
  S()[key][field] = value;
  if (key === 'children' && (field === 'y' || field === 'm')) S().children.edited = true;
}

/** Fills in the usual time at home for the number of children, until the person has written their own. */
function scrChildren(value) {
  scr('children', 'count', value);
  const a = S().children;
  const count = Number(value);
  if (a.edited || !Number.isInteger(count) || count < 1 || count > 20) return;
  a.y = String(count * CARE_YEARS_PER_CHILD);
  a.m = '';
  document.getElementById('scr-children-y').value = a.y;
  document.getElementById('scr-children-y-m').value = a.m;
}

function scrToggle(key, field, value) {
  scr(key, field, value);
  render();
}

function scrOverlap(value) {
  invalidateIntake();
  S().overlap = value;
}

function timeFields(key, yField = 'y', mField = 'm') {
  const a = S()[key];
  const id = `scr-${key}-${yField}`;
  return `<div class="fieldgrid"><div><label for="${id}">År</label>`
    + `<input id="${id}" type="number" min="0" max="60" step="1" value="${esc(a[yField])}" oninput="scr('${key}','${yField}',this.value)"></div>`
    + `<div><label for="${id}-m">Måneder</label>`
    + `<input id="${id}-m" type="number" min="0" max="11" step="1" value="${esc(a[mField])}" oninput="scr('${key}','${mField}',this.value)"></div></div>`;
}

function yesNo(key, label) {
  const a = S()[key];
  return `<div class="answer-buttons" role="group" aria-label="${esc(label)}">`
    + [['yes', 'Ja'], ['no', 'Nei']].map(([v, t]) =>
      `<button type="button" aria-pressed="${a.has === v}" onclick="scrToggle('${key}','has','${v}')">${t}</button>`).join('')
    + `</div>`;
}

function ownFirmFields(key) {
  const a = S()[key];
  return `<label class="checkline"><input type="checkbox" ${a.own ? 'checked' : ''} `
    + `onchange="scrToggle('${key}','own',this.checked)">Noe av dette var arbeid i eget firma eller som selvstendig</label>`
    + (a.own ? `<p class="small">Hvor lenge av tiden over var det eget firma? Den erfaringen vurderes separat.</p>${timeFields(key, 'ownY', 'ownM')}` : '');
}

function qCard(n, text, inner) {
  return `<div class="card question-card"><h2>${n}. ${text}</h2>${inner}</div>`;
}

function intakeHistory() {
  const s = S();
  const q1 = qCard(1, 'Hvor lenge har du jobbet i Norge til sammen?',
    `<p class="small">Ta med nåværende jobb, tidligere jobber, deltidsjobber og arbeid i eget firma. Ikke ta med au pair eller verneplikt.</p>`
    + timeFields('norway'));
  const q2 = qCard(2, 'Hvor lenge har du jobbet i andre land enn Norge?',
    `<p class="small">Ikke ta med au pair eller verneplikt.</p>`
    + timeFields('abroad') + ownFirmFields('abroad'));
  const q3 = qCard(3, 'Har du jobbet som au pair?', yesNo('aupair', 'Har du jobbet som au pair?')
    + (s.aupair.has === 'yes' ? timeFields('aupair') : ''));
  const q4 = qCard(4, 'Har du avtjent verneplikt i Norge eller et annet land?', yesNo('military', 'Har du avtjent verneplikt?')
    + (s.military.has === 'yes'
      ? timeFields('military')
        + `<label for="scr-military-country">Land</label><select id="scr-military-country" onchange="scr('military','country',this.value)">`
        + `<option value="NO" ${s.military.country === 'NO' ? 'selected' : ''}>Norge</option>`
        + `<option value="" ${s.military.country === '' ? 'selected' : ''}>Annet land</option></select>`
      : ''));
  const q5 = qCard(5, 'Har du barn?', yesNo('children', 'Har du barn?')
    + (s.children.has === 'yes'
      ? `<label for="scr-children-count">Hvor mange barn?</label><input id="scr-children-count" type="number" min="1" max="20" step="1" `
        + `value="${esc(s.children.count)}" oninput="scrChildren(this.value)">`
        + `<p class="small">Hvor lenge var du hjemme med omsorg for barna? Vi fyller inn 3 år per barn. Endre det hvis det ikke stemmer, `
        + `og ta bare med tid du ikke har oppgitt som jobb, au pair eller verneplikt.</p>`
        + timeFields('children')
        + `<p class="small">Hva som faktisk teller som ansiennitet avhenger av avtalen, og arbeidsgiveren avgjør.</p>`
      : ''));
  const q6 = qCard(6, 'Har du hatt andre perioder med arbeid eller omsorg i hjemmet?',
    `<p class="small">Ikke ta med tiden du allerede har oppgitt for omsorg for barn.</p>` + yesNo('otherHome', 'Andre perioder i hjemmet?')
    + (s.otherHome.has === 'yes'
      ? `<label for="scr-other-type">Hva slags periode?</label><select id="scr-other-type" onchange="scr('otherHome','type',this.value)">`
        + `<option value="care_work" ${s.otherHome.type === 'care_work' ? 'selected' : ''}>Omsorg (barn, eldre eller syke)</option>`
        + `<option value="home_work" ${s.otherHome.type === 'home_work' ? 'selected' : ''}>Arbeid i hjemmet</option></select>`
        + timeFields('otherHome')
      : ''));
  const overlap = `<div class="card question-card"><h2>Har noen av periodene du har oppgitt vært samtidig?</h2>`
    + `<p class="small">Ellers risikerer vi å summere jobb, au pair og omsorg for samme tidsrom.</p>`
    + `<select aria-label="Samtidige perioder" onchange="scrOverlap(this.value)">`
    + [['', 'Velg'], ['no', 'Nei'], ['yes', 'Ja'], ['unsure', 'Usikker']].map(([v, t]) =>
      `<option value="${v}" ${s.overlap === v ? 'selected' : ''}>${t}</option>`).join('') + `</select></div>`;
  return intakeProgress(2) + `<section class="intake-work">${title('Arbeid og erfaring', 'Hvilken erfaring har du?',
    'Et grovt anslag er nok. Du trenger ikke vite eksakt hvor lenge hver erfaring varte.Deltidsarbeid oppgir du som tiden du var ansatt, ikke omregnet til heltidsarbeid. '
    + 'Har du hatt flere jobber samtidig, teller du perioden én gang. Du trenger ikke finne frem attester nå.')}`
    + q1 + q2 + q3 + q4 + q5 + q6 + overlap + intakeError()
    + `<div class="actions"><button class="btn" onclick="submitScreening()">Se resultatet</button>`
    + `<button class="textbtn" onclick="go(1)">Tilbake</button></div></section>`;
}

function timeValue(a, yField = 'y', mField = 'm') {
  const y = a[yField] === '' ? 0 : Number(a[yField]);
  const m = a[mField] === '' ? 0 : Number(a[mField]);
  if (!Number.isInteger(y) || y < 0 || y > 60 || !Number.isInteger(m) || m < 0 || m > 11) return null;
  return { years: y, months: m, total: y * 12 + m };
}

/** How many of the answers have time in them. Only with two or more can periods have happened at the same time. */
function periodCount() {
  const s = S();
  const hasTime = a => (timeValue(a)?.total || 0) > 0;
  return [s.norway, s.abroad].filter(hasTime).length
    + [s.aupair, s.military, s.children, s.otherHome].filter(a => a.has === 'yes' && hasTime(a)).length;
}

/** Returns an error text in Norwegian, or '' when the answers can be sent. */
function screeningError() {
  const s = S();
  for (const [key, n] of [['norway', 1], ['abroad', 2]]) {
    const t = timeValue(s[key]);
    if (!t) return `Spørsmål ${n}: oppgi år (0–60) og måneder (0–11) som hele tall.`;
    if (s[key].own) {
      const own = timeValue(s[key], 'ownY', 'ownM');
      if (!own || own.total === 0) return `Spørsmål ${n}: oppgi hvor lenge det var eget firma.`;
      if (own.total > t.total) return `Spørsmål ${n}: tiden i eget firma kan ikke være lengre enn den totale tiden.`;
    }
  }
  for (const [key, n] of [['aupair', 3], ['military', 4], ['children', 5], ['otherHome', 6]]) {
    const a = s[key];
    if (a.has === '') return `Spørsmål ${n}: svar ja eller nei.`;
    if (a.has === 'yes') {
      const t = timeValue(a);
      if (!t) return `Spørsmål ${n}: oppgi år (0–60) og måneder (0–11) som hele tall.`;
      // No time at home is a real answer for children: the person may have worked the whole time.
      if (t.total === 0 && key !== 'children') return `Spørsmål ${n}: oppgi hvor lenge, eller svar nei.`;
    }
  }
  if (s.children.has === 'yes') {
    const c = Number(s.children.count);
    if (!Number.isInteger(c) || c < 1 || c > 20) return 'Spørsmål 5: oppgi antall barn (1–20).';
  }
  if (periodCount() > 1 && !s.overlap) return 'Svar på om noen av periodene har vært samtidige.';
  return '';
}

function submitScreening() {
  intake.error = screeningError();
  if (intake.error) { render(); return; }
  submitEstimate();
}

/** The request body for POST /api/estimates. Payslip values are sent only as the estimate API accepts them. */
function buildEstimate() {
  const s = S();
  const pct = percentValue(intake.percent);
  const body = { positionPercent: pct, experiences: [] };
  // Without a fixed position (0%) there is no salary to compare with; the server then shows the full-time pay only.
  if (pct > 0) body.currentAnnualSalary = Math.round(Number(intake.salary) * pct / 100);
  body.agreementId = intake.agreementId;
  // The AI's suggestion goes back unchanged, so the server can keep it next to the final choice (ids only).
  if (intake.aiAgreementId) body.suggestedAgreementId = intake.aiAgreementId;
  if (intake.aiJobCategory) body.suggestedJobCategory = intake.aiJobCategory;
  if (intake.jobCategory) body.jobCategory = intake.jobCategory;
  if (intake.stillingskode) body.stillingskode = intake.stillingskode;
  if (intake.lonnstrinn !== '') body.lonnstrinn = Number(intake.lonnstrinn);
  if (intake.ansiennitetsdato) body.ansiennitetsdato = intake.ansiennitetsdato;

  const dur = t => ({ years: t.years, months: t.months });
  const screening = {};
  for (const [key, field] of [['norway', 'workInNorway'], ['abroad', 'workAbroad']]) {
    const t = timeValue(s[key]);
    if (t.total > 0) {
      screening[field] = { duration: dur(t), approximate: s[key].approx };
      if (s[key].own) screening[field].selfEmployed = dur(timeValue(s[key], 'ownY', 'ownM'));
    }
  }
  if (s.aupair.has === 'yes') {
    screening.auPair = { duration: dur(timeValue(s.aupair)), approximate: s.aupair.approx };
  }
  if (s.military.has === 'yes') {
    screening.militaryService = { duration: dur(timeValue(s.military)), approximate: s.military.approx };
    if (s.military.country) screening.militaryService.country = s.military.country;
  }
  if (s.children.has === 'yes') {
    screening.childCare = { children: Number(s.children.count), duration: dur(timeValue(s.children)),
      approximate: s.children.approx };
  }
  if (s.otherHome.has === 'yes') {
    screening.otherHome = { type: s.otherHome.type, duration: dur(timeValue(s.otherHome)),
      approximate: s.otherHome.approx };
  }
  // With a single period there is nothing to overlap with.
  screening.periodsOverlap = periodCount() > 1 ? s.overlap.toUpperCase() : 'NO';
  if (Object.keys(screening).length > 1) body.screening = screening;
  return body;
}

async function submitEstimate() {
  const body = buildEstimate();
  // The steps follow what the server does, in order.
  const progress = showProgress('Beregner anslaget', 'Tallene regnes ut i kode, ikke av en KI-modell.', [
    { label: 'Sender opplysningene', weight: 10, ms: 400 },
    { label: 'Teller ansiennitet måned for måned', weight: 25, ms: 700 },
    { label: 'Slår opp laveste lønnstrinn i avtalen', weight: 20, ms: 700 },
    { label: 'Sammenligner med lønnen din', weight: 20, ms: 900 }]);
  const res = await callApi('/api/estimates', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body)
  });
  if (res.ok) await progress.finish(); else progress.close();
  if (res.ok && res.data) {
    intake.result = toResult(res.data);
  } else if (res.status === 422 && res.data?.availableAgreements) {
    intake.result = { kind: 'unavailable', monthly: 0,
      message: 'Vi klarte ikke å finne riktig tariffavtale ut fra arbeidsgiveren. Gå tilbake og velg avtalen selv.' };
  } else if (res.status === 422 && res.data) {
    intake.result = { kind: 'unavailable', monthly: 0, message: res.data.detail || 'Ingen beregning for denne avtalen ennå.' };
  } else {
    intake.result = { kind: 'error', monthly: 0, message: errorText(res) };
  }
  go(3);
}

function toResult(data) {
  if (!data.differenceFromCurrent) return { kind: 'reference', monthly: 0, api: data };
  const pct = percentValue(intake.percent) / 100;
  const min = Number(data.differenceFromCurrent.min);
  const max = Number(data.differenceFromCurrent.max);
  const kind = min > 0 ? 'potential' : max > 0 ? 'possible' : 'none';
  // The page leads with the most the person can get, so the amount is the top of the range.
  return { kind, monthly: max > 0 ? max * pct / 12 : 0, api: data };
}

/* ---------- step 3: the result ---------- */

const LEVELS = { high: 'høy', medium: 'middels', low: 'lav' };

function fmtYears(n) {
  return Number(n).toLocaleString('nb-NO', { maximumFractionDigits: 2 }) + ' år';
}

// Decorative: the text next to it carries the meaning, so colour is never the only signal.
// The colour follows the monthly increase (before tax, at the person's position percentage), even though the
// page headline is now yearly: above 2000 kr/month is above 24 000 kr/year.
const STATUS_ICONS = {
  green: '<path class="mark" d="M22 42q14 14 28 0"/>',
  lightgreen: '<path class="mark" d="M24 43q12 7 24 0"/>',
  yellow: '<path class="mark" d="M24 44h24"/>'
};

function statusTier(monthly) {
  return monthly > 2000 ? 'green' : monthly >= 1000 ? 'lightgreen' : 'yellow';
}

function statusIcon(monthly) {
  const tier = statusTier(monthly);
  return `<svg class="status-icon ${tier}" viewBox="0 0 72 72" aria-hidden="true" focusable="false">`
    + `<circle class="face" cx="36" cy="36" r="31"/><circle class="dot" cx="26" cy="29" r="3.5"/>`
    + `<circle class="dot" cx="46" cy="29" r="3.5"/>${STATUS_ICONS[tier]}</svg>`;
}

function fmtMonths(m) {
  const y = Math.floor(m / 12), r = m % 12;
  return [y ? `${y} år` : '', r ? `${r} mnd` : ''].filter(Boolean).join(' ') || '0 mnd';
}

/** What one entered period gave: months that count, months that are uncertain, or nothing. */
function countedText(p) {
  const parts = [];
  if (p.countedMonths > 0) parts.push(`teller ${fmtMonths(p.countedMonths)}`);
  if (p.possibleExtraMonths > 0) parts.push(`${fmtMonths(p.possibleExtraMonths)} er usikkert`);
  return parts.join(', ') || 'teller ikke';
}

/** Every period the person entered with its own length, and the total of all of them (overlap not removed). */
function enteredCard(d) {
  const rows = (d.perExperience || []).filter(p => p.enteredMonths > 0);
  if (!rows.length) return '';
  const total = rows.reduce((sum, p) => sum + p.enteredMonths, 0);
  return `<div class="card"><h2>Erfaringen du har oppgitt</h2><ul class="small">`
    + rows.map(p => `<li>${esc(p.label || 'Periode ' + (p.index + 1))}: <b>${fmtMonths(p.enteredMonths)}</b>, ${countedText(p)}</li>`).join('')
    + `</ul><p><b>Til sammen: ${fmtMonths(total)}</b></p>`
    + `<p class="small">Summen er alt du oppga. Det som teller kan være mindre, `
    + `fordi tariffavtalen ikke teller alle typer erfaring, setter tak på noen (for eksempel omsorgsarbeid), og bare teller måneder som overlapper én gang.</p></div>`;
}

/**
 * The "free call" question, on the result page itself: the person answers Ja or Nei. Only after Ja is the calendar
 * embedded here, since loading it contacts Calendly (an external service). Nothing is loaded before that.
 * Empty when no booking link is set up.
 */
function bookingCta() {
  if (!bookingReady()) return '';
  const answer = intake.bookingAnswer || '';
  const buttons = `<div class="answer-buttons" role="group" aria-label="Vil du ha en gratis samtale?">`
    + [['yes', 'Ja'], ['no', 'Nei']].map(([v, t]) =>
      `<button type="button" aria-pressed="${answer === v}" onclick="answerBooking('${v}')">${t}</button>`).join('')
    + `</div>`;
  const question = `<h2>Vil du ha en gratis samtale om ansienniteten din?</h2>`
    + `<p>Vi går gjennom anslaget og hva som trengs for å få ansienniteten riktig registrert. Gratis og uforpliktende. `
    + `Du betaler bare hvis lønnen din øker.</p>`;
  if (answer === 'yes') {
    return `<div class="cta">${question}${buttons}`
      + `<p class="small">Velg en tid som passer. Kalenderen hentes fra Calendly, en ekstern tjeneste. Navn og e-post du `
      + `skriver der deles med Calendly. Anslaget ditt blir ikke delt. <a href="#personvern">Personvern</a></p>`
      + `<iframe class="booking-frame" src="${esc(bookingUrl)}" title="Kalender for å booke samtale" loading="lazy" `
      + `referrerpolicy="no-referrer" style="width:100%;height:700px;border:0"></iframe></div>`;
  }
  return `<div class="cta">${question}${buttons}`
    + (answer === 'no' ? `<p class="small">Greit. Du kan ombestemme deg når som helst.</p>`
      : `<p class="small">Hvis du svarer ja, vises kalenderen her på siden. Den hentes fra Calendly, en ekstern tjeneste.</p>`)
    + `</div>`;
}

/** The person answered the question: show or hide the calendar in the page. */
function answerBooking(answer) {
  intake.bookingAnswer = answer;
  render();
  if (answer === 'yes') document.querySelector('.booking-frame')?.scrollIntoView({ block: 'center' });
}

/**
 * The seniority shown is the most the agreement allows, with every uncertain period accepted (owner decision).
 * `note` says how much of it is certain; it is empty when all of it is.
 */
function seniorityShown(d) {
  const counted = Number(d.countedYears);
  const most = Math.max(counted, Number(d.countedYearsIfAllAccepted) || 0);
  const note = most <= counted ? ''
    : counted > 0 ? `${fmtYears(counted)} regner vi som sikre. Resten må arbeidsgiveren godta.`
      : 'Arbeidsgiveren må godta periodene før de teller.';
  return { most, note };
}

/** No fixed position or salary: show the agreement's full-time pay for the seniority shown, no comparison. */
function referenceCard(d) {
  const { most, note } = seniorityShown(d);
  const conf = d.confidence || { level: 'low', reasons: [] };
  return `<span class="badge">Årslønn etter avtalen</span><h1>Slik ser årslønnen din<br>ut i full stilling.</h1>`
    + `<p class="lead">Vi tror du kan ha opptil <b>${fmtYears(most)}</b> ansiennitet. Da er minstelønnen etter avtalen `
    + `<b>${money(Number(d.estimatedMinimumSalary.max))}</b> per år før skatt, regnet for en 100 % stilling.</p>`
    + (note ? `<p class="small">${note}</p>` : '')
    + `<p class="small">Du har ikke fast stillingsprosent, så vi sammenligner ikke med lønnen din. `
    + `Det du faktisk får utbetalt avhenger av hvor mye du jobber.</p>`
    + `<p class="small">Hvor sikkert er anslaget? <b>${esc(LEVELS[conf.level] || conf.level)}</b></p>`
    + bookingCta()
    + enteredCard(d)
    + `<div class="card"><h2>Dette bygger anslaget på</h2><ul class="small">`
    + `<li>Tariffavtale: ${esc(d.agreementApplied)} (satser fra ${esc(d.rulesValidFrom)})</li>`
    + `<li>${jobKindLabel()}: ${esc(d.jobCategory)}</li>`
    + `<li>Dette er minstelønn etter tariffavtalen. Arbeidsgiveren din kan betale mer.</li>`
    + `<li>Anslaget bygger på opplysningene du ga. Arbeidsgiveren din avgjør hva som godkjennes, og alle perioder må dokumenteres.</li>`
    + `</ul></div><p class="small">${esc(d.disclaimer)}</p>`;
}

function resultCard(r) {
  const d = r.api;
  if (r.kind === 'reference') return referenceCard(d);
  const pct = percentValue(intake.percent) / 100;
  const diffMax = Number(d.differenceFromCurrent.max);
  const cv = d.creditedVsCounted;
  const perYear = diffMax > 0 ? diffMax * pct : 0;
  const { most, note } = seniorityShown(d);
  const years = fmtYears(most);
  const basisText = cv ? (cv.basis === 'lonnstrinn' ? 'ut fra lønnstrinnet på lønnsslippen' : 'ut fra ansiennitetsdatoen på lønnsslippen') : '';
  const certain = note ? `<p class="small">${note}</p>` : '';
  let head;
  if (r.kind === 'none') {
    head = `<span class="badge">Ingen økning i minstelønn</span><h1>Lønnen din ligger på eller<br>over minstelønnen.</h1>`
      + `<p class="lead">Vi tror du kan ha opptil ${years} ansiennitet`
      + (cv ? `, og du er registrert med ${fmtYears(cv.creditedYears)}` : '')
      + `. Etter avtalen gir det ikke høyere minstelønn enn du har. Arbeidsgiveren kan likevel ha regnet ansienniteten annerledes.</p>`
      + certain;
  } else {
    const extra = cv ? most - Number(cv.creditedYears) : 0;
    const more = !cv ? ''
      : extra > 0 ? ` Det er <b>${fmtYears(extra)}</b> mer enn du er registrert med.`
        : ' Det er ikke mer enn du allerede er registrert med.';
    head = (r.kind === 'potential'
        ? `<span class="badge">Mulighet for høyere lønn</span><h1>Du kan ha rett til<br>høyere lønn.</h1>`
        : `<span class="badge amber">Kan være mulig</span><h1>Det kan være mulig<br>å få høyere lønn.</h1>`)
      + `<p class="lead">Vi tror du kan ha opptil <b>${years}</b> ansiennitet.${more} `
      + `Det kan gi opptil <b>${money(perYear)}</b> mer i året.</p>`
      + certain;
  }
  const summary = `<div class="stat3">`
    + `<div><span>1. Registrert ansiennitet</span><strong>${cv ? fmtYears(cv.creditedYears) : 'Ikke funnet'}</strong>`
    + `<small>${cv ? basisText : 'Last opp lønnsslippen for å se dette'}</small></div>`
    + `<div><span>2. Du kan ha opptil</span><strong>${years}</strong>`
    + `<small>${note ? `${fmtYears(d.countedYears)} er sikre` : 'ansiennitet som teller'}</small></div>`
    + `<div><span>3. Mulig lønnsøkning</span><strong>${perYear > 0 ? money(perYear) : 'Ingen'}</strong>`
    + `<small>${perYear > 0 ? `per år før skatt · ${esc(intake.percent)} % stilling` : 'etter avtalen'}</small></div></div>`;
  const conf = d.confidence || { level: 'low', reasons: [] };
  const assumed = d.agreementSuggestion?.assumed
    ? `<div class="notice">Avtalen er antatt ut fra arbeidsgivernavnet. Kontroller at den stemmer.</div>` : '';
  // Deliberately brief: the page names the assumptions but does not show how the figures were reached.
  const assumptions = `<div class="card"><h2>Dette bygger anslaget på</h2><ul class="small">`
    + `<li>Tariffavtale: ${esc(d.agreementApplied)} (satser fra ${esc(d.rulesValidFrom)})</li>`
    + `<li>${jobKindLabel()}: ${esc(d.jobCategory)}</li>`
    + `<li>Beløpet er regnet for din stillingsprosent (${esc(intake.percent)} %) og er før skatt.</li>`
    + `<li>Dette er minstelønn etter tariffavtalen. Arbeidsgiveren din kan allerede betale mer.</li>`
    + `<li>Anslaget bygger på opplysningene du ga. Arbeidsgiveren din avgjør hva som godkjennes, og alle perioder må dokumenteres.</li>`
    + `</ul><p class="small">Les mer: <a href="#faq">spørsmål og svar</a> · <a href="#om">om ansiennitet</a> · `
    + `<a href="#avtaler">avtaler og regler</a></p></div>`;
  const monthly = perYear / 12;
  const cta = !bookingReady() ? ''
    : r.kind === 'none'
    ? (intake.bookingAnswer ? bookingCta() : `<p class="small">Tror du likevel at ansienniteten din er feil? `
      + `<button class="textbtn" onclick="answerBooking('yes')">Snakk med oss</button></p>`)
    : bookingCta();
  return statusIcon(monthly) + head + summary + assumed
    + `<p class="small">Hvor sikkert er anslaget? <b>${esc(LEVELS[conf.level] || conf.level)}</b></p>`
    + cta
    + enteredCard(d)
    + assumptions
    + `<p class="small">${esc(d.disclaimer)}</p>`;
}

// Where the booking opens. The button always works with this link; the server (BOOKING_URL) can replace it, and
// only an explicit empty setting on the server hides the button.
const DEFAULT_BOOKING_URL = 'https://calendly.com/larshaakon/gjennomgang-ansiennitet';
let bookingUrl = DEFAULT_BOOKING_URL;

function loadConfig() {
  fetch('/api/config')
    .then(r => (r.ok ? r.json() : null))
    .then(config => {
      if (!config || !('bookingUrl' in config)) return; // keep the default
      bookingUrl = typeof config.bookingUrl === 'string' && config.bookingUrl.startsWith('https://')
        ? config.bookingUrl : null;
      if (intake.started) render();
    })
    .catch(() => { /* keep the default */ });
}

function bookingReady() {
  return bookingUrl !== null;
}

function intakeResult() {
  const r = intake.result;
  let content;
  if (r.api) {
    content = resultCard(r);
  } else if (r.kind === 'unavailable') {
    content = `<span class="badge amber">Ingen beregning ennå</span><h1>Vi kan ikke gi et anslag<br>ennå.</h1>`
      + `<p class="lead">${esc(r.message)}</p><button class="btn" onclick="go(1)">Se over opplysningene</button>`;
  } else {
    content = `<span class="badge amber">Noe gikk galt</span><h1>Vi fikk ikke laget<br>et anslag.</h1>`
      + `<p class="lead">${esc(r.message)}</p><button class="btn" onclick="go(2)">Prøv igjen</button>`;
  }
  return intakeProgress(3) + `<section class="intake-work result-page">${content}<div class="actions">`
    + `<button class="textbtn" onclick="go(2)">Endre svarene mine</button>`
    + `<button class="textbtn" onclick="go(0)">Til forsiden</button></div></section>`;
}

document.addEventListener('DOMContentLoaded', () => {
  loadAgreements();
  loadConfig();
});
