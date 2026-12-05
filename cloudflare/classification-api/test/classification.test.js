// API de classificação partilhada: criar, abrir e responder a um pedido, com as validações de valores.
import { test } from "node:test";
import assert from "node:assert/strict";

import { ALLOWED_ORIGIN, call, createEnv } from "./helpers.js";

const DAY = Date.UTC(2026, 10, 3, 12);

function sampleRequest(overrides = {}) {
  return {
    schema: "pt.carteira.classification-request",
    version: 2,
    requestId: "1b4e28ba-2fa1-41d2-883f-0016d3cca427",
    createdAt: DAY,
    expenses: [
      { transactionId: 1, date: DAY, title: "Continente", displayTitle: "Continente", amount: 42.5, active: true,
        settlementIncomeId: null, budgets: [{ id: 10, name: "Supermercado" }, { id: 11, name: "Casa" }] },
      { transactionId: 2, date: DAY, title: "Farmácia", displayTitle: "Farmácia", amount: 7.5, active: true,
        settlementIncomeId: null, budgets: [{ id: 12, name: "Saúde" }] },
      { transactionId: 3, date: DAY, title: "Jantar", displayTitle: "Jantar", amount: 30, active: true,
        settlementIncomeId: null, budgets: [{ id: 10, name: "Supermercado" }] }
    ],
    incomes: [
      { transactionId: 100, date: DAY, title: "MB Way Ana", displayTitle: "MB Way Ana", amount: 22.5, active: true, previousExpenseIds: [] }
    ],
    ...overrides
  };
}

// Despesa 1 → orçamento 10; despesa 3 dividida em 15 € (orçamento 10) + 15 € (sem orçamento);
// a receita de 22,50 € liquida a despesa 2 (7,50 €) e a parte sem orçamento da despesa 3 (15 €).
function sampleResponse(overrides = {}) {
  return {
    schema: "pt.carteira.classification-response",
    version: 2,
    requestId: "1b4e28ba-2fa1-41d2-883f-0016d3cca427",
    assignments: [{ transactionId: 1, budgetId: 10 }, { transactionId: 3, budgetId: 10 }],
    settlements: [{ incomeId: 100, expenseIds: [2], expensePartRefs: [{ transactionId: 3, partIndex: 1 }] }],
    expenseSplits: [{ transactionId: 3, parts: [{ title: "Eu", amount: 15, budgetId: 10 }, { title: "Ana", amount: 15, budgetId: null }] }],
    ...overrides
  };
}

async function createTask(env, request = sampleRequest(), options = {}) {
  const result = await call(env, "/api/create", { body: { request }, ...options });
  return result;
}

test("pedido completo: criar, abrir, responder e voltar a abrir", async () => {
  const env = createEnv();
  const created = await createTask(env);
  assert.equal(created.status, 201);
  assert.match(created.body.token, /^[A-Za-z0-9_-]{43}$/);
  assert.equal(created.headers.get("Access-Control-Allow-Origin"), ALLOWED_ORIGIN);

  // O token não fica guardado em claro.
  const stored = env.DB.sqlite.prepare("SELECT token_hash FROM classification_tasks").get();
  assert.notEqual(stored.token_hash, created.body.token);
  assert.match(stored.token_hash, /^[0-9a-f]{64}$/);

  const loaded = await call(env, "/api/load", { body: { token: created.body.token } });
  assert.equal(loaded.status, 200);
  assert.deepEqual(loaded.body.request, sampleRequest());
  assert.equal(loaded.body.response, null);

  const submitted = await call(env, "/api/submit", { body: { token: created.body.token, response: sampleResponse() } });
  assert.equal(submitted.status, 200, submitted.text);

  const reloaded = await call(env, "/api/load", { body: { token: created.body.token } });
  assert.deepEqual(reloaded.body.response, sampleResponse());

  const again = await call(env, "/api/submit", { body: { token: created.body.token, response: sampleResponse() } });
  assert.equal(again.status, 409);
});

test("origem: só a página da Carteira pode chamar a API", async () => {
  const env = createEnv();
  assert.equal((await createTask(env, sampleRequest(), { origin: null })).status, 403);
  assert.equal((await createTask(env, sampleRequest(), { origin: "https://evil.example" })).status, 403);
  const preflight = await call(env, "/api/create", { method: "OPTIONS", origin: "https://evil.example" });
  assert.equal(preflight.status, 403);
  const allowed = await call(env, "/api/create", { method: "OPTIONS" });
  assert.equal(allowed.status, 204);
  assert.equal(allowed.headers.get("Access-Control-Allow-Origin"), ALLOWED_ORIGIN);
  assert.equal(env.DB.sqlite.prepare("SELECT COUNT(*) AS n FROM classification_tasks").get().n, 0);
});

test("pedidos inválidos são recusados", async () => {
  const env = createEnv();
  const cases = [
    sampleRequest({ schema: "outro" }),
    sampleRequest({ version: 1 }),
    sampleRequest({ requestId: "nao-e-um-uuid" }),
    sampleRequest({ expenses: [] }),
    // Movimento repetido
    sampleRequest({ incomes: [{ ...sampleRequest().incomes[0], transactionId: 1 }] }),
    // Valor com menos de um cêntimo
    sampleRequest({ expenses: [{ ...sampleRequest().expenses[0], amount: 0.001 }] }),
    // Despesa liquidada por uma receita que não a lista
    sampleRequest({
      expenses: [{ ...sampleRequest().expenses[0], active: false, budgets: [], settlementIncomeId: 100 }],
      incomes: [{ ...sampleRequest().incomes[0], active: false, previousExpenseIds: [2] }]
    }),
    // Mais de 500 movimentos
    sampleRequest({
      expenses: Array.from({ length: 501 }, (_, i) => ({ ...sampleRequest().expenses[1], transactionId: i + 1 })),
      incomes: []
    })
  ];
  for (const request of cases) {
    const result = await createTask(env, request);
    assert.equal(result.status, 400, JSON.stringify(result.body));
  }
  assert.equal(env.DB.sqlite.prepare("SELECT COUNT(*) AS n FROM classification_tasks").get().n, 0);
});

test("respostas que não batem certo ao cêntimo são recusadas", async () => {
  const env = createEnv();
  const { body } = await createTask(env);
  const base = sampleResponse();
  const cases = {
    "liquidação diferente da receita": sampleResponse({
      settlements: [{ incomeId: 100, expenseIds: [2], expensePartRefs: [] }]
    }),
    "orçamento que não estava no pedido": sampleResponse({ assignments: [{ transactionId: 1, budgetId: 12 }, base.assignments[1]] }),
    "divisão que não soma o valor original": sampleResponse({
      expenseSplits: [{ transactionId: 3, parts: [{ title: "Eu", amount: 15, budgetId: 10 }, { title: "Ana", amount: 14.99, budgetId: null }] }]
    }),
    "parte com frações de cêntimo": sampleResponse({
      expenseSplits: [{ transactionId: 3, parts: [{ title: "Eu", amount: 14.995, budgetId: 10 }, { title: "Ana", amount: 15.005, budgetId: null }] }]
    }),
    "parte com orçamento liquidada": sampleResponse({
      settlements: [{ incomeId: 100, expenseIds: [2], expensePartRefs: [{ transactionId: 3, partIndex: 0 }] }]
    }),
    "despesa classificada e liquidada ao mesmo tempo": sampleResponse({
      assignments: [{ transactionId: 2, budgetId: 12 }, base.assignments[1]],
      settlements: [{ incomeId: 100, expenseIds: [2], expensePartRefs: [{ transactionId: 3, partIndex: 1 }] }]
    }),
    "divisão com orçamento sem a classificação correspondente": sampleResponse({ assignments: [{ transactionId: 1, budgetId: 10 }] }),
    "resposta de outro pedido": sampleResponse({ requestId: "2b4e28ba-2fa1-41d2-883f-0016d3cca427" })
  };
  for (const [name, response] of Object.entries(cases)) {
    const result = await call(env, "/api/submit", { body: { token: body.token, response } });
    assert.equal(result.status, 400, `${name}: ${JSON.stringify(result.body)}`);
  }
  const loaded = await call(env, "/api/load", { body: { token: body.token } });
  assert.equal(loaded.body.response, null);
});

test("ligações inválidas, desconhecidas e expiradas", async () => {
  const env = createEnv();
  assert.equal((await call(env, "/api/load", { body: { token: "curto" } })).status, 400);
  assert.equal((await call(env, "/api/load", { body: { token: "!".repeat(43) } })).status, 400);
  const unknown = Buffer.alloc(32, 7).toString("base64url");
  assert.equal((await call(env, "/api/load", { body: { token: unknown } })).status, 404);

  const { body } = await createTask(env);
  env.DB.sqlite.prepare("UPDATE classification_tasks SET expires_at = ?").run(Date.now() - 1);
  const expired = await call(env, "/api/load", { body: { token: body.token } });
  assert.equal(expired.status, 410);
  assert.equal(env.DB.sqlite.prepare("SELECT COUNT(*) AS n FROM classification_tasks").get().n, 0);
});

test("no máximo 10 pedidos por dia por endereço de rede", async () => {
  const env = createEnv();
  for (let i = 0; i < 10; i++) assert.equal((await createTask(env)).status, 201);
  assert.equal((await createTask(env)).status, 429);
  assert.equal((await createTask(env, sampleRequest(), { ip: "198.51.100.1" })).status, 201);
  // O endereço não é guardado, só um hash.
  const rows = env.DB.sqlite.prepare("SELECT ip_hash FROM creation_rate_limits").all();
  assert.ok(rows.every((row) => /^[0-9a-f]{64}$/.test(row.ip_hash)));
});

test("dados expirados e contadores de dias anteriores são apagados", async () => {
  const env = createEnv();
  const { body } = await createTask(env);
  await createTask(env, sampleRequest(), { ip: "198.51.100.2" });
  env.DB.sqlite.prepare("UPDATE classification_tasks SET expires_at = ? WHERE rowid = 1").run(Date.now() - 1);
  env.DB.sqlite.prepare("INSERT INTO creation_rate_limits (ip_hash, day_number, count) VALUES ('velho', 1, 3)").run();
  await call(env, "/api/load", { body: { token: "A".repeat(43) } });
  assert.equal(env.DB.sqlite.prepare("SELECT COUNT(*) AS n FROM classification_tasks").get().n, 1);
  assert.equal(env.DB.sqlite.prepare("SELECT COUNT(*) AS n FROM creation_rate_limits WHERE ip_hash = 'velho'").get().n, 0);
  assert.equal((await call(env, "/api/load", { body: { token: body.token } })).status, 404);
});
