// Ligação ao banco (Enable Banking): rotas, limites de pedidos e chave privada.
// Os pedidos à Enable Banking são simulados; nenhum teste sai para a rede.
import { test } from "node:test";
import assert from "node:assert/strict";
import { verify } from "node:crypto";

import { APP_RETURN_URL, BANK_RATE_LIMITS, currentPem, encryptText } from "../src/bank.js";
import { call, createEnv, jsonResponse, mockFetch, newPrivateKeyPem } from "./helpers.js";

const DEVICE = Buffer.alloc(32, 1).toString("base64url");
const OTHER_DEVICE = Buffer.alloc(32, 2).toString("base64url");

/** Confirma que o pedido à Enable Banking leva um JWT da aplicação assinado com esta chave. */
function assertSignedWith(init, publicKey) {
  const token = init.headers.Authorization.replace(/^Bearer /, "");
  const [header, payload, signature] = token.split(".");
  assert.equal(JSON.parse(Buffer.from(header, "base64url")).kid, "app-de-teste");
  assert.equal(JSON.parse(Buffer.from(payload, "base64url")).aud, "api.enablebanking.com");
  assert.ok(verify("RSA-SHA256", Buffer.from(`${header}.${payload}`), publicKey, Buffer.from(signature, "base64url")),
    "assinatura do JWT");
}

function fakeEnableBanking(publicKey) {
  return mockFetch((url, init) => {
    if (publicKey) assertSignedWith(init, publicKey);
    const path = new URL(url).pathname;
    if (path === "/aspsps") return jsonResponse({ aspsps: [{ name: "Novo Banco", country: "PT" }, { name: "Millennium BCP", country: "PT" }] });
    if (path === "/auth") return jsonResponse({ url: "https://banco.example/autorizar?id=1" });
    if (path === "/sessions" && init.method === "POST") {
      // Só os códigos emitidos pelo "banco" (começam por "codigo") são válidos.
      if (!String(JSON.parse(init.body).code).startsWith("codigo")) return jsonResponse({ message: "Invalid code" }, 400);
      return jsonResponse({
        session_id: "sessao-1",
        accounts: [{ uid: "conta-1", account_id: { iban: "PT50000000000000000000000" }, name: "Conta à ordem", currency: "EUR" }],
        access: { valid_until: "2027-06-01T00:00:00Z" }
      });
    }
    if (path === "/accounts/conta-1/transactions") {
      return jsonResponse({
        transactions: [
          { status: "BOOK", transaction_amount: { amount: "12.34" }, credit_debit_indicator: "DBIT", transaction_date: "2026-11-30",
            booking_date: "2026-12-01", remittance_information: ["COMPRA", "CONTINENTE"], entry_reference: "e1" },
          { status: "PDNG", transaction_amount: { amount: "1000" }, credit_debit_indicator: "CRDT", value_date: "2026-12-02",
            debtor: { name: "Empresa SA" }, transaction_id: "t2" },
          { status: "RJCT", transaction_amount: { amount: "5" }, credit_debit_indicator: "DBIT", booking_date: "2026-12-02" },
          { status: "BOOK", transaction_amount: { amount: "0" }, credit_debit_indicator: "DBIT", booking_date: "2026-12-02" }
        ]
      });
    }
    if (path.startsWith("/sessions/") && init.method === "DELETE") return jsonResponse({});
    return jsonResponse({ message: "inesperado: " + path }, 404);
  });
}

function bankEnv() {
  const key = newPrivateKeyPem();
  return { env: createEnv({ ENABLE_BANKING_PRIVATE_KEY: key.pem }), key };
}

const count = (env, sql) => env.DB.sqlite.prepare(sql).get().n;

/** Regresso do banco: devolve o link para a app que a página mostra (com state e code). */
async function bankReturn(env, state, code = "codigo") {
  const page = await call(env, `/banco/callback?state=${state}&code=${code}`, { method: "GET", origin: null });
  assert.equal(page.status, 200, page.text);
  const href = page.text.match(/href="([^"]+)"/)[1].replace(/&amp;/g, "&");
  assert.ok(href.startsWith(APP_RETURN_URL + "?"), href);
  const params = new URL(href.replace(APP_RETURN_URL, "https://app.invalid/")).searchParams;
  return { state: params.get("state"), code: params.get("code"), page };
}

/** Fluxo completo de ligação, como a app faz: start → banco → callback → finish. */
async function linkAccount(env, device = DEVICE, aspsp = "Novo Banco") {
  const started = await call(env, "/api/bank/start", { body: { deviceToken: device, aspsp }, origin: null });
  assert.equal(started.status, 200, started.text);
  const { state } = env.DB.sqlite.prepare("SELECT state FROM bank_pending ORDER BY created_at DESC LIMIT 1").get();
  const back = await bankReturn(env, state);
  return call(env, "/api/bank/finish", { body: { deviceToken: device, state: back.state, code: back.code }, origin: null });
}

test("não há rotas públicas para ver ou substituir a chave privada", async () => {
  const { env } = bankEnv();
  const enableBanking = fakeEnableBanking();
  try {
    assert.equal((await call(env, "/banco/configurar", { method: "GET", origin: null })).status, 404);
    const replaced = await call(env, "/api/bank/key", { body: { pem: newPrivateKeyPem().pem }, origin: null });
    assert.equal(replaced.status, 404);
    assert.equal((await call(env, "/api/bank/status", { method: "GET", origin: null })).status, 404);
    assert.equal(enableBanking.calls.length, 0);
    assert.equal(count(env, "SELECT COUNT(*) AS n FROM bank_config"), 0);
  } finally {
    enableBanking.restore();
  }
});

test("métodos errados e identificadores de dispositivo inválidos", async () => {
  const { env } = bankEnv();
  const enableBanking = fakeEnableBanking();
  try {
    assert.equal((await call(env, "/api/bank/start", { method: "GET", origin: null })).status, 405);
    assert.equal((await call(env, "/api/bank/banks", { body: {}, origin: null })).status, 405);
    const invalid = await call(env, "/api/bank/accounts", { body: { deviceToken: "curto" }, origin: null });
    assert.equal(invalid.status, 400);
    assert.equal(enableBanking.calls.length, 0);
  } finally {
    enableBanking.restore();
  }
});

test("ligar uma conta e trazer os movimentos (assinados com a chave do secret)", async () => {
  const { env, key } = bankEnv();
  const enableBanking = fakeEnableBanking(key.publicKey);
  try {
    const banks = await call(env, "/api/bank/banks?country=pt", { method: "GET", origin: null });
    assert.deepEqual(banks.body.banks.map((b) => b.name), ["Millennium BCP", "Novo Banco"]);

    const started = await call(env, "/api/bank/start", { body: { deviceToken: DEVICE, aspsp: "Millennium BCP" }, origin: null });
    assert.equal(started.status, 200, started.text);
    assert.equal(started.body.url, "https://banco.example/autorizar?id=1");
    const { state } = env.DB.sqlite.prepare("SELECT state FROM bank_pending").get();

    // O regresso do banco não liga nada: só devolve o código à app deste telemóvel.
    const back = await bankReturn(env, state);
    assert.equal(back.code, "codigo");
    assert.match(back.page.text, /Millennium BCP: acesso autorizado/);
    assert.equal(count(env, "SELECT COUNT(*) AS n FROM bank_sessions"), 0);
    assert.ok(!enableBanking.calls.some((c) => new URL(c.url).pathname === "/sessions"), "o código não foi trocado no regresso");

    const finished = await call(env, "/api/bank/finish", { body: { deviceToken: DEVICE, state: back.state, code: back.code }, origin: null });
    assert.equal(finished.status, 200, finished.text);
    assert.deepEqual(finished.body, { aspsp: "Millennium BCP", accounts: 1 });
    assert.equal(count(env, "SELECT COUNT(*) AS n FROM bank_pending"), 0);
    const again = await call(env, "/api/bank/finish", { body: { deviceToken: DEVICE, state: back.state, code: back.code }, origin: null });
    assert.equal(again.status, 410, "cada pedido só se conclui uma vez");

    const accounts = await call(env, "/api/bank/accounts", { body: { deviceToken: DEVICE }, origin: null });
    assert.deepEqual(accounts.body.accounts.map((a) => [a.uid, a.name, a.aspsp]), [["conta-1", "Conta à ordem", "Millennium BCP"]]);

    const result = await call(env, "/api/bank/transactions",
      { body: { deviceToken: DEVICE, accountUid: "conta-1", dateFrom: "2026-11-01" }, origin: null });
    assert.equal(result.status, 200, result.text);
    assert.deepEqual(result.body.transactions, [
      { id: "e1", date: "2026-11-30", bookingDate: "2026-12-01", amount: -12.34, description: "COMPRA CONTINENTE", pending: false },
      { id: "t2", date: "2026-12-02", bookingDate: "2026-12-02", amount: 1000, description: "Empresa SA", pending: true }
    ]);
    assert.deepEqual(result.body.statuses, { BOOK: 2, PDNG: 1, RJCT: 1 });
    assert.equal(result.body.dateFrom, "2026-11-01");
  } finally {
    enableBanking.restore();
  }
});

test("um dispositivo não vê as contas de outro", async () => {
  const { env } = bankEnv();
  const enableBanking = fakeEnableBanking();
  try {
    assert.equal((await linkAccount(env)).status, 200);
    const before = enableBanking.calls.length;

    const accounts = await call(env, "/api/bank/accounts", { body: { deviceToken: OTHER_DEVICE }, origin: null });
    assert.deepEqual(accounts.body.accounts, []);
    const stolen = await call(env, "/api/bank/transactions", { body: { deviceToken: OTHER_DEVICE, accountUid: "conta-1" }, origin: null });
    assert.equal(stolen.status, 403);
    const removed = await call(env, "/api/bank/disconnect", { body: { deviceToken: OTHER_DEVICE, accountUid: "conta-1" }, origin: null });
    assert.deepEqual(removed.body.removedUids, []);
    assert.equal(enableBanking.calls.length, before, "não houve pedidos à Enable Banking");
    assert.equal(count(env, "SELECT COUNT(*) AS n FROM bank_sessions"), 1);

    const own = await call(env, "/api/bank/disconnect", { body: { deviceToken: DEVICE, accountUid: "conta-1" }, origin: null });
    assert.deepEqual(own.body.removedUids, ["conta-1"]);
    assert.equal(count(env, "SELECT COUNT(*) AS n FROM bank_sessions"), 0);
  } finally {
    enableBanking.restore();
  }
});

test("um link de autorização começado noutro telemóvel não liga o banco a esse telemóvel", async () => {
  const { env } = bankEnv();
  const enableBanking = fakeEnableBanking();
  try {
    // O atacante começa uma ligação no telemóvel dele e envia o link do banco à vítima, que autoriza.
    await call(env, "/api/bank/start", { body: { deviceToken: OTHER_DEVICE, aspsp: "Novo Banco" }, origin: null });
    const { state } = env.DB.sqlite.prepare("SELECT state FROM bank_pending").get();
    const back = await bankReturn(env, state, "codigo-da-vitima");
    // O código fica no telemóvel da vítima. O atacante tem o state mas não o código, e nada ficou ligado.
    assert.equal(count(env, "SELECT COUNT(*) AS n FROM bank_sessions"), 0);
    const guessed = await call(env, "/api/bank/finish", { body: { deviceToken: OTHER_DEVICE, state, code: "palpite" }, origin: null });
    assert.notEqual(guessed.status, 200);

    // A app da vítima tenta concluir com o seu próprio identificador: recusado, e o pedido deixa de servir.
    const { env: env2 } = bankEnv();
    await call(env2, "/api/bank/start", { body: { deviceToken: OTHER_DEVICE, aspsp: "Novo Banco" }, origin: null });
    const state2 = env2.DB.sqlite.prepare("SELECT state FROM bank_pending").get().state;
    const back2 = await bankReturn(env2, state2, "codigo-da-vitima");
    const before = enableBanking.calls.length;
    const victim = await call(env2, "/api/bank/finish", { body: { deviceToken: DEVICE, state: back2.state, code: back2.code }, origin: null });
    assert.equal(victim.status, 403);
    assert.equal(enableBanking.calls.length, before, "o código não chegou a ser trocado");
    const attacker = await call(env2, "/api/bank/finish", { body: { deviceToken: OTHER_DEVICE, state: back2.state, code: back2.code }, origin: null });
    assert.equal(attacker.status, 410);
    assert.equal(count(env2, "SELECT COUNT(*) AS n FROM bank_sessions"), 0);
    assert.ok(back.code);
  } finally {
    enableBanking.restore();
  }
});

test("pedidos de ligação: limite diário e limpeza dos que nunca foram concluídos", async () => {
  const { env } = bankEnv();
  const enableBanking = fakeEnableBanking();
  try {
    env.DB.sqlite.prepare("INSERT INTO bank_pending (state, device_hash, aspsp, created_at) VALUES ('velho', 'x', 'Banco', ?)")
      .run(Date.now() - 2 * 60 * 60 * 1000);
    for (let i = 0; i < BANK_RATE_LIMITS.start; i++) {
      const started = await call(env, "/api/bank/start", { body: { deviceToken: DEVICE, aspsp: "Novo Banco" }, origin: null });
      assert.equal(started.status, 200, started.text);
    }
    assert.equal(count(env, "SELECT COUNT(*) AS n FROM bank_pending WHERE state = 'velho'"), 0);
    const blocked = await call(env, "/api/bank/start", { body: { deviceToken: DEVICE, aspsp: "Novo Banco" }, origin: null });
    assert.equal(blocked.status, 429);
    assert.equal(count(env, "SELECT COUNT(*) AS n FROM bank_pending"), BANK_RATE_LIMITS.start);
    const otherNetwork = await call(env, "/api/bank/start",
      { body: { deviceToken: DEVICE, aspsp: "Novo Banco" }, origin: null, ip: "198.51.100.9" });
    assert.equal(otherNetwork.status, 200);
  } finally {
    enableBanking.restore();
  }
});

test("todas as rotas do banco têm limite diário", async () => {
  const { env } = bankEnv();
  const enableBanking = fakeEnableBanking();
  try {
    for (let i = 0; i < BANK_RATE_LIMITS.banks; i++) {
      assert.equal((await call(env, "/api/bank/banks", { method: "GET", origin: null })).status, 200);
    }
    assert.equal((await call(env, "/api/bank/banks", { method: "GET", origin: null })).status, 429);
    const callsBefore = enableBanking.calls.length;
    for (let i = 0; i < BANK_RATE_LIMITS.accounts; i++) {
      await call(env, "/api/bank/accounts", { body: { deviceToken: DEVICE }, origin: null });
    }
    assert.equal((await call(env, "/api/bank/accounts", { body: { deviceToken: DEVICE }, origin: null })).status, 429);
    assert.equal(enableBanking.calls.length, callsBefore);
  } finally {
    enableBanking.restore();
  }
});

test("ligação expirada ou desconhecida no regresso do banco", async () => {
  const { env } = bankEnv();
  env.DB.sqlite.prepare("INSERT INTO bank_pending (state, device_hash, aspsp, created_at) VALUES ('antigo', 'x', 'Banco', ?)")
    .run(Date.now() - 2 * 60 * 60 * 1000);
  const expired = await call(env, "/banco/callback?state=antigo&code=c", { method: "GET", origin: null });
  assert.equal(expired.status, 400);
  assert.match(expired.text, /expirou/);
  const unknown = await call(env, "/banco/callback?state=nada&code=c", { method: "GET", origin: null });
  assert.equal(unknown.status, 400);
  // O texto vindo do pedido é escapado na página.
  const injected = await call(env, "/banco/callback?state=%3Cscript%3E", { method: "GET", origin: null });
  assert.doesNotMatch(injected.text, /<script>/);
  // Recusa no banco: mostra o motivo (escapado) e o pedido deixa de servir.
  env.DB.sqlite.prepare("INSERT INTO bank_pending (state, device_hash, aspsp, created_at) VALUES ('recusado', 'x', 'Banco', ?)").run(Date.now());
  const refused = await call(env, "/banco/callback?state=recusado&error=%3Cb%3Enao%3C%2Fb%3E", { method: "GET", origin: null });
  assert.equal(refused.status, 400);
  assert.match(refused.text, /não autorizou o acesso: &lt;b&gt;nao&lt;\/b&gt;/);
  assert.equal(count(env, "SELECT COUNT(*) AS n FROM bank_pending"), 0);
  // O código vindo do banco é escapado no link para a app.
  env.DB.sqlite.prepare("INSERT INTO bank_pending (state, device_hash, aspsp, created_at) VALUES ('ok', 'x', '<i>Banco</i>', ?)").run(Date.now());
  const page = await call(env, '/banco/callback?state=ok&code=%22%3E%3Cscript%3E', { method: "GET", origin: null });
  assert.doesNotMatch(page.text, /<script>|<i>/);
});

test("sessões com o consentimento expirado são apagadas", async () => {
  const { env } = bankEnv();
  const insert = env.DB.sqlite.prepare(
    "INSERT INTO bank_sessions (session_id, device_hash, aspsp, accounts_json, valid_until, created_at) VALUES (?, 'x', 'Banco', '[]', ?, ?)");
  const day = 86400000;
  const iso = (ms) => new Date(ms).toISOString();
  insert.run("expirada", iso(Date.now() - 3 * day), Date.now() - 200 * day);
  insert.run("expirou-hoje", iso(Date.now() - 60 * 60 * 1000), Date.now() - 180 * day);
  insert.run("valida", "2099-01-01T00:00:00.000000+00:00", Date.now() - 10 * day);
  insert.run("antiga-sem-validade", null, Date.now() - 200 * day);
  insert.run("recente-sem-validade", null, Date.now() - 10 * day);
  await call(env, "/api/bank/accounts", { body: { deviceToken: DEVICE }, origin: null });
  const left = env.DB.sqlite.prepare("SELECT session_id FROM bank_sessions ORDER BY session_id").all().map((r) => r.session_id);
  assert.deepEqual(left, ["expirou-hoje", "recente-sem-validade", "valida"]);
});

test("chave privada: cópia antiga na D1, rotação pelo secret e serviço por configurar", async () => {
  const oldKey = newPrivateKeyPem();
  const { env } = bankEnv();
  env.DB.sqlite.prepare("INSERT INTO bank_config (name, value) VALUES ('private_key', ?)").run(await encryptText(env, oldKey.pem));
  assert.equal(await currentPem(env), oldKey.pem);

  // O workflow gerou uma chave nova: a cópia antiga já não decifra e passa a valer o secret.
  const rotated = newPrivateKeyPem();
  const rotatedEnv = { ...env, ENABLE_BANKING_PRIVATE_KEY: rotated.pem };
  assert.equal(await currentPem(rotatedEnv), rotated.pem);
  const enableBanking = fakeEnableBanking(rotated.publicKey);
  try {
    assert.equal((await call(rotatedEnv, "/api/bank/banks", { method: "GET", origin: null })).status, 200);
  } finally {
    enableBanking.restore();
  }

  const unconfigured = { ...env, ENABLE_BANKING_PRIVATE_KEY: undefined };
  await assert.rejects(currentPem(unconfigured), (error) => error.status === 503);
  const response = await call(unconfigured, "/api/bank/banks", { method: "GET", origin: null, ip: "198.51.100.3" });
  assert.equal(response.status, 503);
});
