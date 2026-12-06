// Ligação ao banco através da Enable Banking (PSD2, só leitura).
// A chave privada vem do secret ENABLE_BANKING_PRIVATE_KEY (gerado pelo workflow enable-banking-keys.yml).
// Bases de dados antigas podem ter ainda uma cópia cifrada na D1 (enviada pela antiga página /banco/configurar).
// A chave nunca é devolvida e não há nenhuma rota pública para a substituir.
const EB_API = "https://api.enablebanking.com";
const CONSENT_DAYS = 180;
const PENDING_LIFETIME_MS = 60 * 60 * 1000;
// Depois de autorizar, o banco volta ao Worker, que devolve o código à app por este endereço.
// Só a app do telemóvel que começou a ligação a consegue concluir (POST /api/bank/finish com o mesmo deviceToken).
export const APP_RETURN_URL = "pt.jokasman.carteira://banco";

// Pedidos por endereço de rede e por dia, em cada rota (contados como hash diário, sem guardar o IP).
// A app faz poucos pedidos: estes limites só travam abusos, que gastariam a quota da aplicação Enable Banking.
export const BANK_RATE_LIMITS = { banks: 30, start: 10, finish: 20, accounts: 200, transactions: 200, disconnect: 50 };

const enc = new TextEncoder();

function b64url(bytes) {
  let s = "";
  for (const b of bytes) s += String.fromCharCode(b);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}
function b64ToBytes(b64) {
  const bin = atob(b64);
  return Uint8Array.from(bin, (c) => c.charCodeAt(0));
}
function bytesToB64(bytes) {
  let s = "";
  for (const b of bytes) s += String.fromCharCode(b);
  return btoa(s);
}
async function sha256Hex(value) {
  const digest = await crypto.subtle.digest("SHA-256", enc.encode(value));
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, "0")).join("");
}
function json(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff" }
  });
}
function html(body, status = 200) {
  return new Response(`<!doctype html><html lang="pt"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Carteira · Banco</title><style>body{font-family:system-ui,sans-serif;max-width:560px;margin:0 auto;padding:24px;line-height:1.5;color:#18352d;background:#f7f8f5}button,input{font:inherit}button{background:#2f6b4f;color:#fff;border:0;border-radius:12px;padding:12px 18px}.ok{color:#2f6b4f}.err{color:#b04a3a}</style></head><body>${body}</body></html>`, {
    status,
    headers: { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff", "X-Frame-Options": "DENY", "Referrer-Policy": "no-referrer" }
  });
}
function bad(message, status = 400) {
  const e = new Error(message);
  e.status = status;
  return e;
}
function escapeHtml(value) {
  return String(value).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[c]);
}

// ---- chave privada ----
function derLength(n) {
  if (n < 0x80) return [n];
  const bytes = [];
  while (n > 0) { bytes.unshift(n & 0xff); n >>= 8; }
  return [0x80 | bytes.length, ...bytes];
}
function der(tag, content) {
  return Uint8Array.from([tag, ...derLength(content.length), ...content]);
}
function pkcs1ToPkcs8(pkcs1) {
  const version = Uint8Array.from([0x02, 0x01, 0x00]);
  const algorithm = Uint8Array.from([0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00]);
  const octet = der(0x04, pkcs1);
  return der(0x30, Uint8Array.from([...version, ...algorithm, ...octet]));
}
function pemToPkcs8(pem) {
  const text = String(pem || "").trim();
  const match = text.match(/-----BEGIN (RSA )?PRIVATE KEY-----([\s\S]+?)-----END (RSA )?PRIVATE KEY-----/);
  if (!match) throw bad("O ficheiro não contém uma chave privada válida.");
  const bytes = b64ToBytes(match[2].replace(/\s+/g, ""));
  return match[1] ? pkcs1ToPkcs8(bytes) : bytes;
}
async function importSigningKey(pem) {
  return crypto.subtle.importKey("pkcs8", pemToPkcs8(pem), { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]);
}
async function storageKey(env) {
  if (!env.ENABLE_BANKING_PRIVATE_KEY) throw bad("O serviço do banco ainda não está configurado.", 503);
  const digest = await crypto.subtle.digest("SHA-256", enc.encode("carteira-bank-storage:" + env.ENABLE_BANKING_PRIVATE_KEY));
  return crypto.subtle.importKey("raw", digest, "AES-GCM", false, ["encrypt", "decrypt"]);
}
// Só usada nos testes (cópias antigas da chave na D1 foram gravadas assim).
export async function encryptText(env, text) {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const data = await crypto.subtle.encrypt({ name: "AES-GCM", iv }, await storageKey(env), enc.encode(text));
  return bytesToB64(iv) + "." + bytesToB64(new Uint8Array(data));
}
async function decryptText(env, value) {
  const [iv, data] = value.split(".");
  const plain = await crypto.subtle.decrypt({ name: "AES-GCM", iv: b64ToBytes(iv) }, await storageKey(env), b64ToBytes(data));
  return new TextDecoder().decode(plain);
}
export async function currentPem(env) {
  const row = await env.DB.prepare("SELECT value FROM bank_config WHERE name = 'private_key'").first();
  if (row && env.ENABLE_BANKING_PRIVATE_KEY) {
    // A cópia na D1 está cifrada com uma chave derivada do secret. Se o secret foi substituído
    // (chave nova gerada pelo workflow), a cópia antiga já não decifra e passa a valer o secret.
    try {
      return await decryptText(env, row.value);
    } catch (_) {
      // segue para o secret
    }
  }
  if (env.ENABLE_BANKING_PRIVATE_KEY) return env.ENABLE_BANKING_PRIVATE_KEY;
  throw bad("O serviço do banco ainda não está configurado.", 503);
}
async function makeJwt(env, pem) {
  if (!env.ENABLE_BANKING_APP_ID) throw bad("Falta o identificador da aplicação Enable Banking.", 503);
  const key = await importSigningKey(pem);
  const now = Math.floor(Date.now() / 1000);
  const header = b64url(enc.encode(JSON.stringify({ typ: "JWT", alg: "RS256", kid: env.ENABLE_BANKING_APP_ID })));
  const payload = b64url(enc.encode(JSON.stringify({ iss: "enablebanking.com", aud: "api.enablebanking.com", iat: now, exp: now + 3600 })));
  const signature = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, enc.encode(header + "." + payload));
  return header + "." + payload + "." + b64url(new Uint8Array(signature));
}
async function ebFetch(env, path, init = {}, pem = null) {
  const token = await makeJwt(env, pem || await currentPem(env));
  const response = await fetch(EB_API + path, {
    ...init,
    headers: { "Authorization": "Bearer " + token, "Content-Type": "application/json", ...(init.headers || {}) }
  });
  const text = await response.text();
  let body = null;
  try { body = text ? JSON.parse(text) : null; } catch (_) { body = { raw: text.slice(0, 300) }; }
  if (!response.ok) {
    const detail = body && (body.message || body.detail || body.error || body.raw) || response.statusText;
    const e = new Error("Enable Banking: " + String(detail).slice(0, 300));
    e.status = response.status >= 500 ? 502 : 400;
    throw e;
  }
  return body;
}

// ---- dispositivo ----
async function deviceHash(token) {
  if (typeof token !== "string" || !/^[A-Za-z0-9_-]{43}$/.test(token)) throw bad("Identificador do dispositivo inválido.");
  return sha256Hex("carteira-bank-device:" + token);
}
async function readBody(request) {
  const text = await request.text();
  if (text.length > 1024 * 1024) throw bad("Pedido demasiado grande.");
  try { return JSON.parse(text || "{}"); } catch (_) { throw bad("JSON inválido."); }
}

async function enforceRateLimit(request, env, bucket) {
  const limit = BANK_RATE_LIMITS[bucket];
  const source = request.headers.get("CF-Connecting-IP") || "unknown";
  const day = Math.floor(Date.now() / 86400000);
  // Mesma tabela do limite da classificação; a chave inclui a rota, por isso os contadores são separados.
  const key = await sha256Hex(`carteira-bank-rate:${bucket}:${day}:${source}`);
  await env.DB.prepare(
    `INSERT INTO creation_rate_limits (ip_hash, day_number, count) VALUES (?, ?, 1)
     ON CONFLICT (ip_hash, day_number) DO UPDATE SET count = count + 1`
  ).bind(key, day).run();
  const row = await env.DB.prepare("SELECT count FROM creation_rate_limits WHERE ip_hash = ? AND day_number = ?").bind(key, day).first();
  if (row && row.count > limit) throw bad("Foram feitos demasiados pedidos ao serviço do banco. Tenta novamente amanhã.", 429);
}

// ---- páginas ----
function callbackPage(ok, message) {
  return html(`<h1>${ok ? "Banco ligado" : "Ligação não concluída"}</h1><p class="${ok ? "ok" : "err"}">${escapeHtml(message)}</p><p>Volta à app Carteira e toca em <b>Sincronizar</b>.</p>`, ok ? 200 : 400);
}

// ---- operações ----
async function listBanks(url, env) {
  const country = (url.searchParams.get("country") || "PT").toUpperCase().slice(0, 2);
  const data = await ebFetch(env, "/aspsps?country=" + encodeURIComponent(country) + "&psu_type=personal", { method: "GET" });
  const banks = (data && data.aspsps || []).map((a) => ({ name: a.name, country: a.country })).sort((a, b) => a.name.localeCompare(b.name));
  return json({ banks });
}
async function start(request, env) {
  const body = await readBody(request);
  const hash = await deviceHash(body.deviceToken);
  const aspsp = String(body.aspsp || "").trim();
  const country = String(body.country || "PT").toUpperCase().slice(0, 2);
  if (!aspsp || aspsp.length > 200) throw bad("Escolhe o banco.");
  const state = b64url(crypto.getRandomValues(new Uint8Array(24)));
  const validUntil = new Date(Date.now() + CONSENT_DAYS * 86400000).toISOString();
  const auth = await ebFetch(env, "/auth", {
    method: "POST",
    body: JSON.stringify({ access: { valid_until: validUntil }, aspsp: { name: aspsp, country }, state, redirect_url: env.BANK_REDIRECT_URL, psu_type: "personal" })
  });
  await env.DB.prepare("INSERT INTO bank_pending(state, device_hash, aspsp, created_at) VALUES (?, ?, ?, ?)").bind(state, hash, aspsp, Date.now()).run();
  return json({ url: auth.url });
}
async function pendingLink(state, env) {
  const pending = state ? await env.DB.prepare("SELECT device_hash, aspsp, created_at FROM bank_pending WHERE state = ?").bind(state).first() : null;
  return pending && Date.now() - pending.created_at <= PENDING_LIFETIME_MS ? pending : null;
}
// Regresso do banco. O código de autorização NÃO é trocado aqui: segue para a app deste telemóvel, que o troca
// com o seu próprio identificador (finish). Assim, se alguém enviar a outra pessoa um link de autorização começado
// no telemóvel dele, o banco dessa pessoa não fica ligado ao telemóvel de quem enviou o link.
async function callback(url, env) {
  const state = url.searchParams.get("state") || "";
  const code = url.searchParams.get("code") || "";
  const error = url.searchParams.get("error_description") || url.searchParams.get("error");
  const pending = await pendingLink(state, env);
  if (!pending) return callbackPage(false, "Este pedido de ligação expirou ou não é reconhecido. Começa de novo na app.");
  if (!code || code.length > 2048) {
    await env.DB.prepare("DELETE FROM bank_pending WHERE state = ?").bind(state).run();
    return callbackPage(false, "O banco não autorizou o acesso" + (error ? ": " + error : "."));
  }
  const link = APP_RETURN_URL + "?state=" + encodeURIComponent(state) + "&code=" + encodeURIComponent(code);
  return html(`<h1>Falta um passo</h1><p>${escapeHtml(pending.aspsp)}: acesso autorizado. Volta à Carteira neste telemóvel para terminar a ligação.</p>` +
    `<p><a href="${escapeHtml(link)}" style="display:inline-block;background:#2f6b4f;color:#fff;border-radius:12px;padding:12px 18px;text-decoration:none">Voltar à Carteira</a></p>` +
    `<p class="err">Se não foste tu a começar esta ligação na tua app Carteira, fecha esta página.</p>`);
}
async function finish(request, env) {
  const body = await readBody(request);
  const hash = await deviceHash(body.deviceToken);
  const state = String(body.state || "");
  const code = String(body.code || "");
  if (!state || !code || state.length > 100 || code.length > 2048) throw bad("Ligação ao banco inválida. Começa de novo.");
  const pending = await pendingLink(state, env);
  if (!pending) throw bad("Este pedido de ligação expirou ou não é reconhecido. Começa de novo.", 410);
  // Cada pedido só pode ser usado uma vez, aconteça o que acontecer.
  await env.DB.prepare("DELETE FROM bank_pending WHERE state = ?").bind(state).run();
  if (pending.device_hash !== hash) throw bad("Esta autorização foi começada noutro telemóvel. Começa de novo na tua app.", 403);
  const session = await ebFetch(env, "/sessions", { method: "POST", body: JSON.stringify({ code }) });
  const accounts = (session.accounts || []).map((a) => ({
    uid: a.uid,
    iban: a.account_id && a.account_id.iban || null,
    name: a.name || a.product || (a.account_id && a.account_id.iban) || "Conta",
    currency: a.currency || "EUR"
  })).filter((a) => a.uid);
  await env.DB.prepare("INSERT OR REPLACE INTO bank_sessions(session_id, device_hash, aspsp, accounts_json, valid_until, created_at) VALUES (?, ?, ?, ?, ?, ?)")
    .bind(session.session_id, hash, pending.aspsp, JSON.stringify(accounts), session.access && session.access.valid_until || null, Date.now()).run();
  return json({ aspsp: pending.aspsp, accounts: accounts.length });
}
async function deviceAccounts(hash, env) {
  const rows = await env.DB.prepare("SELECT session_id, aspsp, accounts_json, valid_until FROM bank_sessions WHERE device_hash = ? ORDER BY created_at DESC").bind(hash).all();
  const seen = new Set();
  const accounts = [];
  for (const row of rows.results || []) {
    for (const a of JSON.parse(row.accounts_json)) {
      if (seen.has(a.uid)) continue;
      seen.add(a.uid);
      accounts.push({ ...a, aspsp: row.aspsp, validUntil: row.valid_until });
    }
  }
  return accounts;
}
async function accounts(request, env) {
  const body = await readBody(request);
  return json({ accounts: await deviceAccounts(await deviceHash(body.deviceToken), env) });
}
function describe(t) {
  const remittance = Array.isArray(t.remittance_information) ? t.remittance_information.join(" ") : (t.remittance_information || "");
  const counterpart = (t.credit_debit_indicator === "CRDT" ? t.debtor && t.debtor.name : t.creditor && t.creditor.name) || "";
  return (remittance || counterpart || t.bank_transaction_code && t.bank_transaction_code.description || "Movimento").replace(/\s+/g, " ").trim().slice(0, 200);
}
async function transactions(request, env) {
  const body = await readBody(request);
  const hash = await deviceHash(body.deviceToken);
  const uid = String(body.accountUid || "");
  if (!(await deviceAccounts(hash, env)).some((a) => a.uid === uid)) throw bad("Esta conta não está ligada a este dispositivo.", 403);
  const today = new Date().toISOString().slice(0, 10);
  let dateFrom = /^\d{4}-\d{2}-\d{2}$/.test(body.dateFrom || "") ? body.dateFrom : new Date(Date.now() - 90 * 86400000).toISOString().slice(0, 10);
  // A Enable Banking recusa datas de início futuras (ex.: movimentos com data-valor no futuro).
  if (dateFrom > today) dateFrom = today;
  // Movimentos do fim de semana podem ter data de lançamento futura (ex.: segunda-feira).
  const dateTo = new Date(Date.now() + 10 * 86400000).toISOString().slice(0, 10);
  // Indica que o titular está presente (pedido feito por ele na app), para não contar no limite diário de acessos em segundo plano.
  const psuHeaders = {};
  const ip = request.headers.get("CF-Connecting-IP");
  if (ip) psuHeaders["Psu-Ip-Address"] = ip;
  psuHeaders["Psu-User-Agent"] = (request.headers.get("User-Agent") || "Carteira Android").slice(0, 200);
  const out = [];
  const statuses = {};
  let raw = 0;
  let useDateTo = true;
  let continuation = null;
  for (let page = 0; page < 30; page++) {
    const query = "?date_from=" + dateFrom + (useDateTo ? "&date_to=" + dateTo : "") + (continuation ? "&continuation_key=" + encodeURIComponent(continuation) : "");
    let data;
    try {
      data = await ebFetch(env, "/accounts/" + encodeURIComponent(uid) + "/transactions" + query, { method: "GET", headers: psuHeaders });
    } catch (e) {
      if (useDateTo && page === 0 && e.status === 400) { useDateTo = false; page--; continue; }
      throw e;
    }
    for (const t of data.transactions || []) {
      raw++;
      const status = t.status || "BOOK";
      statuses[status] = (statuses[status] || 0) + 1;
      if (!["BOOK", "PDNG", "HOLD"].includes(status)) continue;
      const amount = Number(t.transaction_amount && t.transaction_amount.amount);
      if (!Number.isFinite(amount) || amount === 0) continue;
      // Data do movimento (quando foi feito); a data de lançamento pode ser posterior.
      const date = t.transaction_date || t.value_date || t.booking_date;
      const bookingDate = t.booking_date || t.value_date || date;
      if (!date) continue;
      const signed = (t.credit_debit_indicator === "DBIT" ? -1 : 1) * Math.abs(amount);
      const description = describe(t);
      const ref = t.entry_reference || t.transaction_id || null;
      out.push({ id: ref, date, bookingDate, amount: signed, description, pending: status !== "BOOK" });
    }
    continuation = data.continuation_key;
    if (!continuation) break;
  }
  return json({ transactions: out, raw, statuses, dateFrom, dateTo: useDateTo ? dateTo : null });
}

async function disconnect(request, env) {
  const body = await readBody(request);
  const hash = await deviceHash(body.deviceToken);
  const uid = String(body.accountUid || "");
  const rows = await env.DB.prepare("SELECT session_id, accounts_json FROM bank_sessions WHERE device_hash = ?").bind(hash).all();
  const removedUids = [];
  for (const row of rows.results || []) {
    const accounts = JSON.parse(row.accounts_json);
    if (uid && !accounts.some((a) => a.uid === uid)) continue;
    // Revoga o consentimento na Enable Banking; se já tiver expirado, segue em frente.
    try { await ebFetch(env, "/sessions/" + encodeURIComponent(row.session_id), { method: "DELETE" }); } catch (_) {}
    await env.DB.prepare("DELETE FROM bank_sessions WHERE session_id = ?").bind(row.session_id).run();
    for (const a of accounts) removedUids.push(a.uid);
  }
  return json({ removedUids });
}

let schemaReady = false;
async function ensureSchema(env) {
  if (schemaReady) return;
  await env.DB.batch([
    env.DB.prepare("CREATE TABLE IF NOT EXISTS bank_config (name TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)"),
    env.DB.prepare("CREATE TABLE IF NOT EXISTS bank_pending (state TEXT PRIMARY KEY NOT NULL, device_hash TEXT NOT NULL, aspsp TEXT NOT NULL, created_at INTEGER NOT NULL)"),
    env.DB.prepare("CREATE TABLE IF NOT EXISTS bank_sessions (session_id TEXT PRIMARY KEY NOT NULL, device_hash TEXT NOT NULL, aspsp TEXT NOT NULL, accounts_json TEXT NOT NULL, valid_until TEXT, created_at INTEGER NOT NULL)"),
    env.DB.prepare("CREATE INDEX IF NOT EXISTS bank_sessions_device_idx ON bank_sessions (device_hash)")
  ]);
  schemaReady = true;
}

// Apaga pedidos de ligação por concluir (mais de 1 hora) e sessões com o consentimento expirado há mais de um dia
// (sessões antigas sem validade: 181 dias depois de criadas). Os consentimentos válidos só saem com "Desligar".
export async function cleanupBank(env, now = Date.now()) {
  const expiredBefore = new Date(now - 86400000).toISOString().slice(0, 19);
  await env.DB.batch([
    env.DB.prepare("DELETE FROM bank_pending WHERE created_at < ?").bind(now - PENDING_LIFETIME_MS),
    env.DB.prepare("DELETE FROM bank_sessions WHERE (valid_until IS NOT NULL AND substr(valid_until, 1, 19) < ?) OR (valid_until IS NULL AND created_at < ?)")
      .bind(expiredBefore, now - (CONSENT_DAYS + 1) * 86400000)
  ]);
}

export async function handleBank(request, env, url) {
  try {
    await ensureSchema(env);
    await cleanupBank(env);
    // A chave privada só se muda pelo secret do Worker: as antigas /banco/configurar, /api/bank/key
    // e /api/bank/status (que eram públicas) foram removidas.
    if (url.pathname === "/banco/callback" && request.method === "GET") return await callback(url, env);
    const route = {
      "/api/bank/banks": ["GET", "banks", () => listBanks(url, env)],
      "/api/bank/start": ["POST", "start", () => start(request, env)],
      "/api/bank/finish": ["POST", "finish", () => finish(request, env)],
      "/api/bank/accounts": ["POST", "accounts", () => accounts(request, env)],
      "/api/bank/transactions": ["POST", "transactions", () => transactions(request, env)],
      "/api/bank/disconnect": ["POST", "disconnect", () => disconnect(request, env)]
    }[url.pathname];
    if (!route) return json({ error: "Operação desconhecida." }, 404);
    const [method, bucket, handler] = route;
    if (request.method !== method) return json({ error: "Método não permitido." }, 405);
    await enforceRateLimit(request, env, bucket);
    return await handler();
  } catch (error) {
    const status = Number.isInteger(error.status) ? error.status : 500;
    if (url.pathname.startsWith("/banco/")) return callbackPage(false, status === 500 ? "Ocorreu um erro inesperado." : error.message);
    return json({ error: status === 500 ? "O serviço do banco falhou. Tenta novamente." : error.message }, status);
  }
}
