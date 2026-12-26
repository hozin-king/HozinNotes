// Hozin Notes — Worker sinkronisasi catatan (terpisah dari chat).
// D1: stopwatch-db yang sudah ada, tabel notes_sync_*.
// Server TIDAK pernah melihat teks catatan: klien mengirim ciphertext
// AES-GCM (kunci dari kata sandi sinkron, diturunkan di perangkat).
// Akun = turunan kata sandi pengguna sendiri; token auth dikirim Bearer,
// server hanya menyimpan hash-nya.

function json(obj, status = 200) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: { "content-type": "application/json" },
  });
}

async function sha256Hex(s) {
  const buf = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s));
  return [...new Uint8Array(buf)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

async function auth(req, env, account) {
  const h = req.headers.get("authorization") || "";
  const token = h.startsWith("Bearer ") ? h.slice(7) : "";
  if (!account || !token) return false;
  const row = await env.DB.prepare(
    "SELECT token_hash FROM notes_sync_accounts WHERE account = ?"
  ).bind(account).first();
  if (!row) return false;
  return row.token_hash === (await sha256Hex(token));
}

async function nextSeq(env) {
  const row = await env.DB.prepare(
    "UPDATE notes_sync_counter SET seq = seq + 1 WHERE id = 1 RETURNING seq"
  ).first();
  return row.seq;
}

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    const path = url.pathname.replace(/\/+$/, "") || "/";

    if (path === "/" || path === "/health") {
      return json({ ok: true, service: "hozin-notes-sync" });
    }

    // POST /register {account, token} — pertama kali menang; sesudah itu
    // token yang sama harus cocok (dipakai perangkat lain untuk masuk).
    if (path === "/register" && req.method === "POST") {
      const b = await req.json().catch(() => null);
      if (!b || !b.account || !b.token) return json({ error: "bad_request" }, 400);
      const hash = await sha256Hex(String(b.token));
      const existing = await env.DB.prepare(
        "SELECT token_hash FROM notes_sync_accounts WHERE account = ?"
      ).bind(String(b.account)).first();
      if (existing) {
        if (existing.token_hash !== hash) return json({ error: "wrong_passphrase" }, 401);
        return json({ ok: true, existing: true });
      }
      await env.DB.prepare(
        "INSERT INTO notes_sync_accounts (account, token_hash, created_at) VALUES (?, ?, ?)"
      ).bind(String(b.account), hash, Date.now()).run();
      return json({ ok: true, existing: false });
    }

    const account = url.searchParams.get("account") || "";
    if (!(await auth(req, env, account))) return json({ error: "unauthorized" }, 401);

    // GET /pull?account=&since=<seq>
    if (path === "/pull" && req.method === "GET") {
      const since = parseInt(url.searchParams.get("since") || "0", 10) || 0;
      const { results } = await env.DB.prepare(
        "SELECT uuid, cipher, iv, updated_at, deleted, rev, seq " +
        "FROM notes_sync_notes WHERE account = ? AND seq > ? ORDER BY seq ASC LIMIT 500"
      ).bind(account, since).all();
      const maxSeq = results.length ? results[results.length - 1].seq : since;
      return json({ items: results, seq: maxSeq });
    }

    // POST /push?account= {items:[{uuid,cipher,iv,updatedAt,deleted,baseRev}]}
    // baseRev = rev server terakhir yang diketahui klien (0 = baru).
    // Bila rev server sudah berubah -> konflik, baris server dikembalikan,
    // klien menyimpan salinan konflik lokal (tidak ada yang hilang).
    if (path === "/push" && req.method === "POST") {
      const b = await req.json().catch(() => null);
      if (!b || !Array.isArray(b.items)) return json({ error: "bad_request" }, 400);
      const accepted = [];
      const conflicts = [];
      for (const it of b.items.slice(0, 200)) {
        if (!it.uuid) continue;
        const cur = await env.DB.prepare(
          "SELECT uuid, cipher, iv, updated_at, deleted, rev, seq " +
          "FROM notes_sync_notes WHERE account = ? AND uuid = ?"
        ).bind(account, String(it.uuid)).first();
        const baseRev = Number(it.baseRev || 0);
        if (cur && cur.rev !== baseRev) {
          conflicts.push(cur);
          continue;
        }
        const rev = cur ? cur.rev + 1 : 1;
        const seq = await nextSeq(env);
        await env.DB.prepare(
          "INSERT INTO notes_sync_notes (account, uuid, cipher, iv, updated_at, deleted, rev, seq) " +
          "VALUES (?, ?, ?, ?, ?, ?, ?, ?) " +
          "ON CONFLICT(account, uuid) DO UPDATE SET cipher=excluded.cipher, iv=excluded.iv, " +
          "updated_at=excluded.updated_at, deleted=excluded.deleted, rev=excluded.rev, seq=excluded.seq"
        ).bind(account, String(it.uuid), String(it.cipher || ""), String(it.iv || ""),
               Number(it.updatedAt || Date.now()), it.deleted ? 1 : 0, rev, seq).run();
        accepted.push({ uuid: it.uuid, rev, seq });
      }
      return json({ accepted, conflicts });
    }

    return json({ error: "not_found" }, 404);
  },
};
