// Static demo backend: answers the viewer's api/* calls from sample data in the browser.
// No server, no network. Mirrors the REST API semantics (sorting, prefix, q, field/equals, cursor).
(function () {
  "use strict";
  const realFetch = window.fetch.bind(window);
  let dbPromise = null;
  const db = () => dbPromise || (dbPromise = realFetch("data.json").then((r) => r.json()));
  const json = (status, body) => new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
  const err = (status, code, message) => json(status, { error: { code, message } });
  const b64 = (s) => btoa(unescape(encodeURIComponent(s))).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
  const unb64 = (s) => decodeURIComponent(escape(atob(s.replace(/-/g, "+").replace(/_/g, "/"))));
  const now = () => new Date().toISOString();
  const NOTE = "Static demo with sample data, running entirely in your browser";

  function field(value, path) {
    let v;
    try { v = JSON.parse(value); } catch (e) { return undefined; }
    for (const part of path.split(".")) {
      if (v === null || typeof v !== "object" || Array.isArray(v)) return undefined;
      v = v[part];
    }
    return v !== null && typeof v === "object" ? undefined : v;
  }

  async function handle(path, query) {
    const d = await db();
    const tables = Object.keys(d).sort();
    if (path === "health") return json(200, { status: "ok" });
    if (path === "tables") return json(200, { tables });
    if (path === "stats") {
      const all = tables.map((t) => Object.assign({}, d[t].stats, { scanned_at: now(), note: NOTE }));
      const totals = { tables: all.length, failed_tables: 0 };
      for (const k of ["barrels", "records", "slots", "free_slots", "max_records", "pages", "characters"]) totals[k] = all.reduce((s, t) => s + (t[k] || 0), 0);
      return json(200, { tables: all, totals, scanned_at: now(), note: NOTE });
    }
    if (path === "check") return json(200, { ok: true, tables: tables.length, issues: [], checked_at: now(), scanned_at: now(), note: NOTE });
    const m = path.match(/^tables\/([A-Za-z0-9_-]{1,24})\/(records|search|stats|export)(?:\/([A-Za-z0-9_-]{1,24}))?$/);
    if (!m) return err(404, "not_found", "Unknown endpoint.");
    const t = d[m[1]];
    if (!t) return err(404, "table_not_found", "Unknown table: " + m[1]);
    const recs = t.records.slice().sort((a, b) => (a.key < b.key ? -1 : a.key > b.key ? 1 : 0));
    if (m[2] === "stats") return json(200, Object.assign({}, t.stats, { scanned_at: now(), note: NOTE }));
    if (m[2] === "export") return json(200, { format: "minecraftdb-export", version: 1, table: m[1], exported_at: now(), count: recs.length, records: recs });
    if (m[2] === "records" && m[3]) {
      const r = recs.find((x) => x.key === m[3]);
      return r ? json(200, r) : err(404, "record_not_found", "Record not found.");
    }
    if (m[2] === "records") return json(200, { keys: recs.map((r) => r.key) });
    // search
    const limit = Math.max(1, Math.min(500, parseInt(query.get("limit") || "50", 10) || 50));
    const prefix = query.get("prefix") || "", q = (query.get("q") || "").toLowerCase();
    const f = query.get("field"), eq = (query.get("equals") || "").toLowerCase();
    const matches = recs.filter((r) => r.key.startsWith(prefix)
      && (!q || r.value.toLowerCase().includes(q))
      && (!f || (field(r.value, f) !== undefined && String(field(r.value, f)).toLowerCase() === eq)));
    let after = null;
    if (query.get("cursor")) { try { after = unb64(query.get("cursor")); } catch (e) { return err(400, "invalid_cursor", "Invalid cursor."); } }
    const rest = after === null ? matches : matches.filter((r) => r.key > after);
    const page = rest.slice(0, limit);
    return json(200, { results: page, count: page.length, total: matches.length,
      next_cursor: rest.length > limit ? b64(page[page.length - 1].key) : null });
  }

  window.fetch = function (input, init) {
    const url = typeof input === "string" ? input : input.url;
    const u = new URL(url, location.href);
    const base = new URL("api/", location.href).pathname;
    if (u.origin === location.origin && u.pathname.startsWith(base)) {
      const delay = new Promise((r) => setTimeout(r, 120 + Math.random() * 180)); // feel like a real round trip
      return delay.then(() => handle(decodeURIComponent(u.pathname.slice(base.length)), u.searchParams));
    }
    return realFetch(input, init);
  };
})();
