"""Builds app/src/main/assets/imdb_top250.json: the IMDb Top 250 (community snapshot from
github.com/theapache64/top250) plus runtimes from Cinemeta. Run: python3 tools/build_top250.py"""
import json, re, sys, urllib.request
from concurrent.futures import ThreadPoolExecutor

SRC = "https://raw.githubusercontent.com/theapache64/top250/master/top250_min.json"
META = "https://v3-cinemeta.strem.io/meta/movie/{}.json"
OUT = "app/src/main/assets/imdb_top250.json"

def get(url):
    req = urllib.request.Request(url, headers={"User-Agent": "TuneIn-build/0.1"})
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)

def runtime(s):
    if not s: return 0
    h = re.search(r"(\d+)\s*h", s); m = re.search(r"(\d+)\s*min", s)
    if h or m: return (int(h.group(1)) if h else 0) * 60 + (int(m.group(1)) if m else 0)
    d = re.search(r"\d+", s); return int(d.group()) if d else 0

top = get(SRC)
def enrich(item):
    i, x = item
    imdb = re.search(r"tt\d+", x["imdb_url"]).group()
    try:
        meta = get(META.format(imdb)).get("meta", {})
    except Exception:
        meta = {}
    return {"id": imdb, "name": meta.get("name") or x["name"], "year": str(x.get("year") or ""),
            "runtime": runtime(meta.get("runtime")), "rating": str(x.get("rating") or ""),
            "genres": meta.get("genres") or x.get("genre") or [], "poster": meta.get("poster")}

with ThreadPoolExecutor(8) as ex:
    movies = list(ex.map(enrich, enumerate(top)))
movies.sort(key=lambda m: -float(m["rating"] or 0))
json.dump({"source": SRC, "movies": movies}, open(OUT, "w"), ensure_ascii=False, indent=0)
print(len(movies), "movies;", sum(1 for m in movies if m["runtime"]), "with runtime")
