"""Builds the static GitHub Pages demo (docs/demo/) from the real viewer (demo/index.html).

Usage: python tools/build_pages_demo.py [export.json]
The optional input is {table: {"records": [...], "stats": {...}}} with sample data only.
Without it, the existing docs/demo/data.json is kept and only the HTML is regenerated.
"""
import json, sys
from pathlib import Path

root = Path(__file__).resolve().parent.parent
out = root / "docs" / "demo"
out.mkdir(parents=True, exist_ok=True)

if len(sys.argv) > 1:
    src = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
    data = {}
    for room, (table, t) in enumerate(sorted(src.items())):
        records = [{"key": r["key"], "value": r["value"], "version": r["version"]} for r in t["records"]]
        for r in records:  # never publish anything that is not clearly sample data
            v = json.loads(r["value"])
            assert isinstance(v, dict) and v.get("demo") is True, r["key"]
            assert "@" not in r["value"] or "@example.invalid" in r["value"], r["key"]
        keep = ("table", "barrels", "records", "slots", "free_slots", "max_records", "pages", "characters")
        stats = {k: t["stats"][k] for k in keep}
        stats["library"] = {"room": room, "floor": 1}
        data[table] = {"records": records, "stats": stats}
    (out / "data.json").write_text(json.dumps(data, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")

html = (root / "demo" / "index.html").read_text(encoding="utf-8").replace("\r\n", "\n")
def swap(old, new):
    global html
    assert html.count(old) == 1, old
    html = html.replace(old, new)
swap("<script>\n\"use strict\";", "<script src=\"mock-api.js\"></script>\n<script>\n\"use strict\";")
swap("READ-ONLY DEMO</span>", "LIVE DEMO · SAMPLE DATA</span>")
swap("<title>MinecraftDB – Library (read-only demo)</title>", "<title>MinecraftDB · Live demo</title>")
swap("<footer>", "<footer><a href=\"../\">← MinecraftDB</a> · This demo runs in your browser with sample data. The real viewer talks to the plugin's REST API.<br>")
(out / "index.html").write_text(html, encoding="utf-8")
print("built", out)
