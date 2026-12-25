"""Rebuild the offline photo catalog from pinned exports. See docs/food-library/meal-catalog.md."""
import csv
import gzip
import hashlib
import io
import json
from pathlib import Path
import re
import sqlite3
import sys
import tempfile
import unicodedata
import zipfile

import openpyxl

HERE = Path(__file__).resolve().parent
ASSETS = HERE.parents[1] / "Common/src/mobile/assets/foods"


def key(name):
    value = unicodedata.normalize("NFD", name.lower())
    return " ".join("".join(c if c.isalnum() else " " for c in value
                            if not unicodedata.combining(c)).split())


def nutrients(values, includes_fiber):
    # Missing, censored and trace values cannot be treated as measured zeros.
    try:
        carbs, fiber, protein, fat = (float(str(v).strip().strip("()").replace(",", ".")) for v in values)
    except ValueError:
        return None
    if includes_fiber:
        carbs = round(carbs - fiber, 6)
    result = (carbs, fiber, protein, fat)
    if all(0 <= v <= 100 for v in result) and sum(result) <= 105:
        return result


def sheet(file, index, skip):
    book = openpyxl.load_workbook(file, read_only=True, data_only=True)
    yield from book.worksheets[index].iter_rows(min_row=skip + 1, values_only=True)
    book.close()


def usda(file, kind):
    with zipfile.ZipFile(io.BytesIO(file)) as archive:
        def rows(table):
            path = next(p for p in archive.namelist() if p.endswith("/" + table + ".csv"))
            return csv.DictReader(io.TextIOWrapper(archive.open(path), encoding="utf-8-sig"))
        records = {r["fdc_id"]: (r["description"], {}) for r in rows("food") if r["data_type"] == kind}
        # FNDDS 2019-20 uses USDA nutrient numbers, not FDC identifiers.
        ids = ("205", "291", "203", "204") if kind == "survey_fndds_food" else ("1005", "1079", "1003", "1004")
        for r in rows("food_nutrient"):
            if r["fdc_id"] in records and r["nutrient_id"] in ids:
                records[r["fdc_id"]][1][r["nutrient_id"]] = r["amount"]
        for code, (name, data) in records.items():
            yield code, name, [data.get(i) for i in ids], []


def tables(files):
    for source, file, kind in [("SR", "us", "sr_legacy_food"), ("Foundation", "us2", "foundation_food"),
                               ("FNDDS", "us3", "survey_fndds_food")]:
        yield source, usda(files[file], kind), True
    names = {r["en"]: r["es"] for r in csv.DictReader((l for l in (ASSETS / "reference_names.tsv").open() if not l.startswith("#")), delimiter="\t")}
    for source, file, index, skip, code, name, fields in [
            ("CoFID", "cofid", 3, 3, 0, 1, (11, 25, 9, 10)),
            ("Ciqual", "fr", 0, 1, 6, 7, (16, 26, 14, 17)),
            ("MEXT", "mext", 0, 12, 1, 3, (15, 18, 9, 12)),
            ("BLS", "bls", 0, 1, 0, 2, (18, 21, 12, 15))]:
        stream = io.BytesIO(files[file])
        if file == "bls":
            archive = zipfile.ZipFile(stream)
            stream = io.BytesIO(archive.read(next(n for n in archive.namelist() if "Daten_" in n)))
        yield source, ((r[code], r[name], [r[i] for i in fields],
                        [r[1]] if file == "bls" else [names.get(r[name])])
                       for r in sheet(stream, index, skip) if r[code] and r[name]), False

    def norwegian():
        for r in json.loads(files["nor"])["foods"]:
            data = {n["nutrientId"]: n.get("quantity") for n in r["constituents"] if n.get("unit") == "g"}
            yield r["foodId"], r["foodName"], [data.get(k) for k in ("Karbo", "Fiber", "Protein", "Fett")], []
    yield "Matvaretabellen", norwegian(), False


def build(directory):
    sources = {}
    for line in (HERE / "meal-sources.txt").read_text().splitlines():
        digest, name = line.split()
        data = (directory / name).read_bytes()
        if hashlib.sha256(data).hexdigest() != digest:
            raise ValueError("Unexpected export: " + name)
        sources[name] = data
    db = sqlite3.connect(":memory:")
    db.executescript("""
        CREATE TABLE foods(id INTEGER PRIMARY KEY, source TEXT, code TEXT, name TEXT,
            available_carbs_g REAL, fiber_g REAL, protein_g REAL, fat_g REAL, UNIQUE(source,code));
        CREATE TABLE aliases(food INTEGER, term TEXT, preferred INTEGER);
        CREATE TABLE yields(dry INTEGER PRIMARY KEY, cooked INTEGER, mass_multiplier REAL, reference TEXT);
    """)
    staples = {r[0]: r[1] for r in csv.reader((HERE / "staples_sources.psv").open(), delimiter="|")
               if r and not r[0].startswith("#")}
    labels = {}
    for r in csv.DictReader((ASSETS / "staples.tsv").open(), delimiter="\t"):
        labels[staples[r["key"]]] = [v for k, v in r.items() if len(k) == 2] + [r["key"]]
    extra = {("CoFID", "19-476"): ["bolognese sauce", "bolognese", "meat ragu", "ragù alla bolognese", "соус болоньезе"],
             ("SR", "170848"): ["parmesan", "parmesan cheese", "parmigiano reggiano", "пармезан"]}
    for kind in ("cooked", "dry"):
        extra["SR", staples["pasta_" + kind]] = [food + " " + kind for food in
                                                 ("penne", "spaghetti", "macaroni", "fusilli", "pasta", "rigatoni")]
        extra["SR", staples["rice_white_" + kind]] = ["rice " + kind, "white rice " + kind]
    for source, rows, includes_fiber in tables(sources):
        count = 0
        for code, name, values, aliases in rows:
            macros = nutrients(values, includes_fiber)
            if macros is None:
                continue
            name = " ".join(str(name).split())
            preferred = extra.get((source, code), []) + (labels.get(code, []) if source == "SR" else [])
            food = db.execute("INSERT INTO foods VALUES(NULL,?,?,?,?,?,?,?)", (source, code, name, *macros)).lastrowid
            terms = sorted({key(n) for n in [name, *aliases, *preferred] if n and key(n)})
            db.executemany("INSERT INTO aliases VALUES(?,?,?)", [(food, t, int(bool(preferred))) for t in terms])
            count += 1
        print(source, count, flush=True)
        assert count > 100, source
    # MEXT 2020 cooking conditions, pp. 39-40. Use for comparable preparations
    # only. Never infer cooking yields from a ratio of nutrient concentrations.
    for staple, dry, cooked, factor in [("rice_white", "01083", "01088", 2.10), ("pasta", "01063", "01064", 2.20)]:
        for source, codes in [("MEXT", [dry, cooked]), ("SR", [staples[staple + suffix] for suffix in ("_dry", "_cooked")])]:
            ids = [db.execute("SELECT id FROM foods WHERE source=? AND code=?", (source, c)).fetchone()[0] for c in codes]
            db.execute("INSERT INTO yields VALUES(?,?,?,?)", (*ids, factor, "MEXT 2020 " + cooked))
    db.executescript("""
        CREATE INDEX exact ON aliases(term);
        CREATE VIRTUAL TABLE search USING fts5(term,content='aliases');
        INSERT INTO search(search) VALUES('rebuild');
        PRAGMA user_version=1;
        VACUUM;
    """)
    assert db.execute("PRAGMA integrity_check").fetchone()[0] == "ok"
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / "catalog"
        out = sqlite3.connect(path)
        db.backup(out)
        out.close()
        (ASSETS / "meal-catalog.sqlite.pack").write_bytes(gzip.compress(path.read_bytes(), mtime=0))


if __name__ == "__main__":
    build(Path(sys.argv[1]))
