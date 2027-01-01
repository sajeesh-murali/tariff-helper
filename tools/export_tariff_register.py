"""Exports the tariff register from Lansi_tariffregister.xlsx to JSON files in a folder (UTF-8).

Usage: python -I tools/export_tariff_register.py <Lansi_tariffregister.xlsx> <output folder>
Normally: python -I tools/export_tariff_register.py <xlsx> src/main/resources/register

Files written:
 - tariff-avtaler.json: sheet "Avtaler", columns B-G and O. B-G: Avtale-ID, Avtale, Hvem omfattes?, Avtaleparter,
   Typiske arbeidsgivere, Typiske yrker. O: "Relevant for beregning av ansiennitet - utvalgte utdrag" (the seniority
   rules, sent to the model that assesses the work history; "[...]" marks left-out passages). Null when empty.
 - lonnsgrupper.json: sheet "Lønnsgrupper": Avtale-ID, Gruppe-ID, Lønnsgruppe, Eksempler, Hva skiller gruppen,
   Bruk. Only "candidate" groups are offered to the person; the other uses (blocked, manual, historical) are kept.
 - lonnstabeller.json: sheet "Lønnstabeller" (column B Avtale-ID, C Lønnsgruppe-ID, E Fra år, F Årslønn,
   G Ansiennitetstillegg, K Lønnssystem, L Gyldig fra, M Gyldig til, N Status). Oslo kommune and Staten are left out
   on purpose (the business has excluded them for now).
"agreementId" is added here and is NOT from the Excel file: it links a register row to the agreement file in
src/main/resources/agreements (placeholder agreements have no rules, so the code cannot calculate with them).
"""
import datetime
import json
import os
import sys

import openpyxl

AGREEMENT_FOR = {
    "KS-2026": "ks-hta",
    "OSLO-2026": "oslo-kommune",
    "STAT-2026": "staten",
    "SPEKTER10-UNIO": "spekter",
    "SPEKTER10-LOYS": "spekter",
    "PBL-2026": "pbl",
    "VIRKE-BHG": "virke-barnehager",
    "FUS-2024": "fus",
    "VIRKE-HS": "virke-helse",
    "VIRKE-SPES": "virke-spesialisthelse",
    "NHO-481": "nho-helse-481",
    "NHO-527": "nho-pleie-527",
    "SPEKTER13": "spekter-omrade-13",
    "VIRKE-UTD": "virke-utdanning",
    "SPEKTER12-NOR": "spekter-norlandia",
}
EXCLUDED_FROM_PAY_TABLES = {"OSLO-2026", "STAT-2026"}


def clean(value):
    return " ".join(str(value).split()) if value else ""


def number(value):
    if value is None or value == "":
        return None
    number_value = float(value)
    return int(number_value) if number_value == int(number_value) else number_value


def day(value):
    if value is None or value == "":
        return None
    return value.date().isoformat() if isinstance(value, datetime.datetime) else clean(value)[:10]


def write(folder, name, rows):
    with open(os.path.join(folder, name), "w", encoding="utf-8", newline="\n") as out:
        json.dump(rows, out, ensure_ascii=False, indent=2)
        out.write("\n")
    print(name, len(rows), "rows written")


wb = openpyxl.load_workbook(sys.argv[1], read_only=True, data_only=True)
folder = sys.argv[2]
os.makedirs(folder, exist_ok=True)

avtaler = []
for row in wb["Avtaler"].iter_rows(min_row=6, min_col=2, max_col=15, values_only=True):
    if not row[0]:
        continue
    avtaler.append({
        "id": clean(row[0]),
        "agreementId": AGREEMENT_FOR.get(clean(row[0])),
        "navn": clean(row[1]),
        "hvemOmfattes": clean(row[2]),
        "avtaleparter": clean(row[3]),
        "typiskeArbeidsgivere": clean(row[4]),
        "typiskeYrker": clean(row[5]),
        "ansiennitetsregler": clean(row[13]) or None,
    })
write(folder, "tariff-avtaler.json", avtaler)

grupper = []
for row in wb["Lønnsgrupper"].iter_rows(min_row=6, min_col=1, max_col=6, values_only=True):
    if not row[0]:
        continue
    grupper.append({
        "avtaleId": clean(row[0]),
        "agreementId": AGREEMENT_FOR.get(clean(row[0])),
        "id": clean(row[1]),
        "navn": clean(row[2]),
        "eksempler": clean(row[3]) or None,
        "skiller": clean(row[4]) or None,
        "bruk": clean(row[5]),
    })
write(folder, "lonnsgrupper.json", grupper)

tabeller = []
previous = {}
for row in wb["Lønnstabeller"].iter_rows(min_row=6, min_col=2, max_col=14, values_only=True):
    if not row[0] or clean(row[0]) in EXCLUDED_FROM_PAY_TABLES:
        continue
    entry = {
        "avtaleId": clean(row[0]),
        "gruppeId": clean(row[1]),
        "fraAar": number(row[3]),
        "aarslonn": number(row[4]),
        "tillegg": number(row[5]),
        "lonnssystem": clean(row[9]),
        "gyldigFra": day(row[10]),
        "gyldigTil": day(row[11]),
        "status": clean(row[12]),
    }
    tabeller.append(entry)
    # Check the file against itself: the increment (column G) is the rise from the previous step.
    key = (entry["gruppeId"], entry["gyldigFra"])
    if entry["fraAar"] not in (None, 0) and entry["tillegg"] is not None and key in previous \
            and entry["aarslonn"] is not None and previous[key] is not None \
            and entry["aarslonn"] - previous[key] != entry["tillegg"]:
        print("WARNING: increment differs from the rise in annual salary:", entry["gruppeId"], entry["fraAar"])
    previous[key] = entry["aarslonn"]
write(folder, "lonnstabeller.json", tabeller)
