#!/usr/bin/env python3
"""Synchronise the current week's fixtures from the official LFWTO website."""
from __future__ import annotations

import json
import re
import sys
import unicodedata
from datetime import date, datetime, timedelta
from pathlib import Path
from zoneinfo import ZoneInfo
from urllib.parse import urljoin

import pdfplumber
import requests
from bs4 import BeautifulSoup

BASE = "https://www.lfwto.dz"
HOME = f"{BASE}/?lang=fr"
OUT = Path(__file__).resolve().parents[1] / "data" / "matchs-semaine.json"
HEADERS = {"User-Agent": "Mozilla/5.0 (compatible; LFWTO-ScheduleSync/1.0; +https://www.lfwto.dz)"}
TIME_RE = re.compile(r"(?<!\d)(\d{1,2})\s*[:Hh]\s*(\d{2})(?!\d)")
DATE_RE = re.compile(r"\b(\d{2})/(\d{2})/(\d{4})\b")
CAT_RE = re.compile(r"\bU\s*(20|17|15|13)\b", re.I)
MONTHS_FR = {
    "janvier": 1, "février": 2, "fevrier": 2, "mars": 3, "avril": 4,
    "mai": 5, "juin": 6, "juillet": 7, "août": 8, "aout": 8,
    "septembre": 9, "octobre": 10, "novembre": 11, "décembre": 12,
    "decembre": 12,
}


def clean(value: object) -> str:
    return re.sub(r"\s+", " ", str(value or "")).strip()


def parse_date(value: str) -> date | None:
    m = DATE_RE.search(value)
    if m:
        try:
            return date(int(m.group(3)), int(m.group(2)), int(m.group(1)))
        except ValueError:
            return None
    return None


def parse_time(value: str) -> str:
    compact = re.sub(r"\s+", "", value)
    m = TIME_RE.search(compact) or TIME_RE.search(value)
    if not m:
        # Some PDF text extractors attach the final digit of the year to the time (e.g. 610H30).
        joined = re.fullmatch(r"6(\d{1,2})[Hh](\d{2})", compact)
        if joined:
            return f"{int(joined.group(1)):02d}:{joined.group(2)}"
        return ""
    return f"{int(m.group(1)):02d}:{m.group(2)}"


def category(value: str) -> str:
    m = CAT_RE.search(value)
    return f"U{m.group(1)}" if m else "Honneur"


def in_week(d: date, start: date, end: date) -> bool:
    return start <= d <= end


def add_match(matches: list[dict], d: date | None, cat: str, home: str, away: str,
              venue: str = "", kickoff: str = "", status: str = "", group: str = "",
              source_url: str = "") -> None:
    if not d or not home or not away or home == away:
        return
    if not in_week(d, WEEK_START, WEEK_END):
        return
    home, away = clean(home), clean(away)
    if not home or not away or home.lower() in {"date", "rencontre", "match"}:
        return
    key = (d.isoformat(), cat, group, home.casefold(), away.casefold(), venue.casefold())
    if any(m["_key"] == key for m in matches):
        return
    matches.append({
        "_key": key,
        "date": d.isoformat(),
        "category": cat,
        "group": group,
        "home": home,
        "away": away,
        "venue": clean(venue),
        "time": kickoff,
        "status": status,
        "sourceUrl": source_url,
    })


def parse_article_tables(html: str, article_url: str) -> list[dict]:
    soup = BeautifulSoup(html, "html.parser")
    matches: list[dict] = []
    for table in soup.select("table"):
        context: dict | None = None
        for tr in table.select("tr"):
            cells = [clean(c.get_text(" ", strip=True)) for c in tr.find_all(["td", "th"], recursive=False)]
            cells = [c for c in cells if c]
            if not cells:
                continue
            joined = " | ".join(cells)
            d = next((parse_date(c) for c in cells if parse_date(c)), None)
            cat_match = next((CAT_RE.search(c) for c in cells if CAT_RE.search(c)), None)
            time_value = next((parse_time(c) for c in cells if parse_time(c)), "")
            status = "Déprogrammée" if "déprogramm" in joined.lower() else "Reporté" if "report" in joined.lower() else ""

            if d:
                # Standard LFWTO rows: date, stadium, home, away, [category], time, ...
                if len(cells) >= 4:
                    venue, home, away = cells[1], cells[2], cells[3]
                    cat = f"U{cat_match.group(1)}" if cat_match else "Honneur"
                    add_match(matches, d, cat, home, away, venue, time_value, status, source_url=article_url)
                    context = {"date": d, "venue": venue, "home": home, "away": away}
                continue

            if cat_match and context:
                cat = f"U{cat_match.group(1)}"
                # Continuation rows for U17/U15 often contain only category and time.
                add_match(matches, context["date"], cat, context["home"], context["away"],
                          context["venue"], time_value, status, source_url=article_url)
            elif status and context:
                add_match(matches, context["date"], "Honneur", context["home"], context["away"],
                          context["venue"], time_value, status, source_url=article_url)
    return matches


def parse_french_long_date(text: str) -> date | None:
    normalized = clean(text).lower()
    m = re.search(r"(?:lundi|mardi|mercredi|jeudi|vendredi|samedi|dimanche)?\s*(\d{1,2})\s+([^\W\d_]+)\s+(\d{4})", normalized, re.I)
    if not m:
        return None
    month_name = "".join(ch for ch in unicodedata.normalize("NFD", m.group(2)) if unicodedata.category(ch) != "Mn")
    month = MONTHS_FR.get(month_name)
    if not month:
        return None
    try:
        return date(int(m.group(3)), month, int(m.group(1)))
    except ValueError:
        return None


def parse_u13_pdf(pdf_bytes: bytes, pdf_url: str) -> list[dict]:
    matches: list[dict] = []
    import io
    with pdfplumber.open(io.BytesIO(pdf_bytes)) as pdf:
        for page in pdf.pages:
            tables = page.extract_tables() or []
            page_text = page.extract_text() or ""
            for table in tables:
                flat = " ".join(clean(x) for row in table for x in row if x)
                d = parse_french_long_date(page_text) or parse_french_long_date(flat)
                if not d:
                    continue
                group_m = re.search(r"GROUPE\s*(\d+)", flat, re.I)
                group = f"Groupe {int(group_m.group(1))}" if group_m else ""
                venue_m = re.search(r"Lieu\s*:\s*([^|]+?)(?:\s+Responsible|\s+Responsable|$)", flat, re.I)
                venue = clean(venue_m.group(1)) if venue_m else ""
                current_time = ""
                for row in table:
                    vals = [clean(x) for x in row]
                    vals += [""] * (5 - len(vals))
                    row_text = " | ".join(vals)
                    tm = next((parse_time(v) for v in vals if parse_time(v)), "")
                    if tm:
                        current_time = tm
                    # PDF table columns: date, time, home team, away team, referee.
                    home, away = vals[2], vals[3]
                    if current_time and home and away and home.lower() not in {"rencontre", "horaire"} and away.lower() not in {"arbitre"} and not home.lower().startswith("lieu") and not away.lower().startswith("responsable"):
                        if "report" in row_text.lower():
                            continue
                        add_match(matches, d, "U13", home, away, venue, current_time,
                                  group=group, source_url=pdf_url)
    return matches


def get(url: str) -> requests.Response:
    response = requests.get(url, headers=HEADERS, timeout=30)
    response.raise_for_status()
    return response


def find_weekly_article(home_html: str) -> str:
    soup = BeautifulSoup(home_html, "html.parser")
    candidates: list[tuple[date, str]] = []
    for a in soup.find_all("a", href=True):
        title = clean(a.get_text(" ", strip=True))
        href = urljoin(HOME, a["href"])
        if re.search(r"programmation.*week|programmation du week", title, re.I):
            # Prefer the newest weekly article date if displayed near its card.
            parent_text = clean(a.parent.get_text(" ", strip=True)) if a.parent else title
            dm = re.search(r"20\d{2}-\d{2}-\d{2}", parent_text)
            published = date.fromisoformat(dm.group(0)) if dm else date.min
            candidates.append((published, href))
    if not candidates:
        # Fallback: links whose URL/title context mentions a weekly programme.
        for a in soup.find_all("a", href=True):
            context = clean(a.parent.get_text(" ", strip=True)) if a.parent else clean(a.get_text(" ", strip=True))
            if "programmation" in context.lower() and "week" in context.lower():
                candidates.append((date.min, urljoin(HOME, a["href"])))
    if not candidates:
        raise RuntimeError("Aucun article « Programmation du Week-end » trouvé sur la page d'accueil LFWTO.")
    candidates.sort(key=lambda item: item[0], reverse=True)
    return candidates[0][1]


def main() -> None:
    global WEEK_START, WEEK_END
    today = datetime.now(ZoneInfo("Africa/Algiers")).date()
    WEEK_START = today - timedelta(days=today.weekday())
    WEEK_END = WEEK_START + timedelta(days=6)

    home = get(HOME).text
    article_url = find_weekly_article(home)
    article_response = get(article_url)
    article_soup = BeautifulSoup(article_response.text, "html.parser")
    matches = parse_article_tables(article_response.text, article_url)

    # U13 schedules are published as a linked PDF on the weekly article.
    for a in article_soup.find_all("a", href=True):
        href = urljoin(article_url, a["href"])
        label = clean(a.get_text(" ", strip=True))
        if "u13" in (label + " " + href).lower() and href.lower().endswith(".pdf"):
            pdf_response = get(href)
            matches.extend(parse_u13_pdf(pdf_response.content, href))

    # Remove internal keys and order by date, time, then category.
    matches.sort(key=lambda m: (m["date"], m["time"] or "99:99", m["category"], m["home"]))
    for m in matches:
        m.pop("_key", None)

    payload = {
        "generatedAt": datetime.now(ZoneInfo("Africa/Algiers")).isoformat(timespec="seconds"),
        "weekStart": WEEK_START.isoformat(),
        "weekEnd": WEEK_END.isoformat(),
        "sourceUrl": article_url,
        "matches": matches,
    }
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"Article: {article_url}")
    print(f"Semaine: {WEEK_START} -> {WEEK_END}; rencontres: {len(matches)}")
    print(f"JSON écrit: {OUT}")


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        print(f"ERREUR synchronisation LFWTO: {exc}", file=sys.stderr)
        sys.exit(1)
