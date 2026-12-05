// Ligação ao banco (Enable Banking): rotas, limites de pedidos e chave privada.
// Os pedidos à Enable Banking são simulados; nenhum teste sai para a rede.
import { test } from "node:test";
import assert from "node:assert/strict";
import { verify } from "node:crypto";

import { BANK_RATE_LIMITS, currentPem, encryptText } from "../src/bank.js";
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

    const callback = await call(env, `/banco/callback?state=${state}&code=codigo`, { method: "GET", origin: null });
    assert.equal(callback.status, 200);
    assert.match(callback.text, /Millennium BCP: 1 conta\(s\) autorizada\(s\)/);
    assert.equal(count(env, "SELECT COUNT(*) AS n FROM bank_pending"), 0);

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
    await call(env, "/api/bank/start", { body: { deviceToken: DEVICE, aspsp: "Novo Banco" }, origin: null });
    const { state } = env.DB.sqlite.prepare("SELECT state FROM bank_pending").get();
    await call(env, `/banco/callback?state=${state}&code=codigo`, { method: "GET", origin: null });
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
