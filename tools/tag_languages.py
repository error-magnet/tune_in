"""Adds each film's original language ("lang", ISO 639-1, from TMDB) to the bundled IMDb Top 250,
so the app can keep that channel English-only. Run after build_top250.py:

    python3 tools/tag_languages.py

Reads the TMDB token from local.properties (tmdb.token=...) or the TMDB_TOKEN environment variable.
"""
import json, os, re, urllib.request
from concurrent.futures import ThreadPoolExecutor

ASSET = "app/src/main/assets/imdb_top250.json"


def token():
    if os.environ.get("TMDB_TOKEN"):
        return os.environ["TMDB_TOKEN"]
    for line in open("local.properties"):
        m = re.match(r"\s*tmdb\.token\s*=\s*(.+)", line)
        if m:
            return m.group(1).strip()
    raise SystemExit("No TMDB token: set tmdb.token in local.properties or TMDB_TOKEN")


TOKEN = token()


def lang(imdb_id):
    req = urllib.request.Request(
        f"https://api.themoviedb.org/3/find/{imdb_id}?external_source=imdb_id",
        headers={"Authorization": "Bearer " + TOKEN, "Accept": "application/json"},
    )
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            res = json.load(r).get("movie_results") or []
        return res[0].get("original_language") if res else None
    except Exception:
        return None


data = json.load(open(ASSET))
movies = data["movies"]
with ThreadPoolExecutor(8) as ex:
    langs = list(ex.map(lambda m: lang(m["id"]), movies))
for m, l in zip(movies, langs):
    m["lang"] = l
json.dump(data, open(ASSET, "w"), ensure_ascii=False, indent=0)
en = sum(1 for l in langs if l == "en")
print(f"{len(movies)} movies: {en} English, {sum(1 for l in langs if l and l != 'en')} other, {langs.count(None)} unknown")
