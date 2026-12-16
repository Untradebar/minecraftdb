"""Generates English sample data for the static Pages demo (deterministic, fictional only).

Usage: python tools/make_sample_data.py > sample.json && python tools/build_pages_demo.py sample.json
"""
import json, math, random

rng = random.Random(42)
PAGE_CHARS = 160  # rough page size used for the sample statistics only

def stats(table, records):
    chars = sum(len(r["value"]) for r in records)
    pages = sum(max(1, math.ceil(len(r["value"]) / PAGE_CHARS)) + 1 for r in records)  # +1 header page
    barrels = max(1, math.ceil(len(records) / 27))
    return {"table": table, "barrels": barrels, "records": len(records), "slots": barrels * 27,
            "free_slots": barrels * 27 - len(records), "max_records": 1728, "pages": pages, "characters": chars}

def rec(key, obj):
    obj = {"demo": True, **obj}
    return {"key": key, "value": json.dumps(obj, ensure_ascii=False, separators=(",", ":")), "version": rng.randint(1, 4)}

FIRST = ["Ada", "Alex", "Bea", "Cyra", "Dax", "Elin", "Finn", "Gus", "Hana", "Ivo", "Juno", "Kai", "Lena", "Milo", "Nia",
         "Otto", "Pia", "Quinn", "Rosa", "Sven", "Tara", "Uma", "Vic", "Wren", "Yara", "Zed"]
BIOME = ["plains", "taiga", "desert", "jungle", "badlands", "cherry_grove", "snowy_slopes", "mushroom_fields"]
items = [("diamond", 64), ("iron_ingot", 64), ("oak_log", 64), ("emerald", 64), ("golden_apple", 64), ("ender_pearl", 16),
         ("netherite_ingot", 64), ("redstone", 64), ("book", 64), ("torch", 64), ("bread", 64), ("elytra", 1)]

players = []
for i, name in enumerate(FIRST):
    players.append(rec(f"player_{name.lower()}", {
        "name": name, "joined": f"2026-{1 + i % 12:02d}-{1 + (i * 7) % 28:02d}", "home_biome": rng.choice(BIOME),
        "level": rng.randint(1, 60), "deaths": rng.randint(0, 40), "email": f"{name.lower()}@example.invalid",
        "achievements": rng.sample(["stone_age", "diamonds", "the_end", "monster_hunter", "librarian", "sniper_duel"], 2)}))

products = []
for i, (item, stack) in enumerate(items):
    products.append(rec(f"item_{item}", {"item": item, "stack_size": stack, "price_emeralds": rng.randint(1, 48),
                                         "in_stock": rng.randint(0, 900), "category": "ore" if "ingot" in item or item in ("diamond", "emerald", "redstone") else "misc"}))

orders = []
for i in range(1, 31):
    p = rng.choice(players); pv = json.loads(p["value"])
    lines = [{"item": it, "qty": rng.randint(1, 16)} for it, _ in rng.sample(items, rng.randint(1, 3))]
    orders.append(rec(f"order_{i:04d}", {"player": pv["name"], "status": rng.choice(["new", "shipped", "shipped", "delivered", "lost_in_lava"]),
                                         "lines": lines, "note": "Fictional sample data. Hello from a barrel! 📚" if i % 9 == 0 else None}))

villagers = []
JOBS = ["librarian", "cleric", "armorer", "farmer", "fletcher", "cartographer", "toolsmith", "fisherman"]
for i in range(1, 25):
    job = rng.choice(JOBS)
    villagers.append(rec(f"villager_{i:03d}", {"profession": job, "level": rng.choice(["novice", "apprentice", "journeyman", "expert", "master"]),
                                               "village": rng.choice(["Oakridge", "Sandhaven", "Frostmoor", "Mossbrook"]),
                                               "best_trade": {"gives": "enchanted_book" if job == "librarian" else rng.choice(items)[0], "for_emeralds": rng.randint(1, 38)}}))

out = {}
for name, rows in [("demo_players", players), ("demo_items", products), ("demo_orders", orders), ("demo_villagers", villagers)]:
    out[name] = {"records": rows, "stats": stats(name, rows)}
print(json.dumps(out, ensure_ascii=False))
