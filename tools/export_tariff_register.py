"""Exports columns B-G and O of the sheet 'Avtaler' in tariff_register.xlsm to
src/main/resources/register/tariff-avtaler.json (UTF-8).

Usage: python -I tools/export_tariff_register.py <tariff_register.xlsm> <output.json>

Columns B-G: Avtale-ID, Avtale, Hvem omfattes?, Avtaleparter, Typiske arbeidsgivere, Typiske yrker.
Column O: "Relevant for beregning av ansiennitet - utvalgte utdrag" (the seniority rules, sent to the model that
assesses the work history; "[...]" in the text marks left-out passages). Null when the cell is empty.
"agreementId" is added here and is NOT from the Excel file: it links a register row to the agreement file in
src/main/resources/agreements (placeholder agreements have no rules, so the code cannot calculate with them).
"""
import json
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


def clean(value):
    return " ".join(str(value).split()) if value else ""


wb = openpyxl.load_workbook(sys.argv[1], read_only=True, data_only=True)
rows = []
for row in wb["Avtaler"].iter_rows(min_row=6, min_col=2, max_col=15, values_only=True):
    if not row[0]:
        continue
    rows.append({
        "id": clean(row[0]),
        "agreementId": AGREEMENT_FOR.get(clean(row[0])),
        "navn": clean(row[1]),
        "hvemOmfattes": clean(row[2]),
        "avtaleparter": clean(row[3]),
        "typiskeArbeidsgivere": clean(row[4]),
        "typiskeYrker": clean(row[5]),
        "ansiennitetsregler": clean(row[13]) or None,
    })
with open(sys.argv[2], "w", encoding="utf-8", newline="\n") as out:
    json.dump(rows, out, ensure_ascii=False, indent=2)
    out.write("\n")
print(len(rows), "rows written")
