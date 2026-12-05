// Ajudas para testar o Worker em Node: uma D1 em memória (SQLite do Node) com as migrações
// aplicadas, e uma função que chama o Worker como o Cloudflare faria.
import { DatabaseSync } from "node:sqlite";
import { readdirSync, readFileSync } from "node:fs";
import { generateKeyPairSync } from "node:crypto";

import worker from "../src/index.js";

const MIGRATIONS = new URL("../migrations/", import.meta.url);

export const ALLOWED_ORIGIN = "https://jokasman.github.io";
export const WORKER_URL = "https://carteira-classificacao.example.workers.dev";

class Statement {
  constructor(db, sql, args = []) {
    this.db = db;
    this.sql = sql;
    this.args = args;
  }
  bind(...args) {
    return new Statement(this.db, this.sql, args);
  }
  async run() {
    const result = this.db.prepare(this.sql).run(...this.args);
    return { success: true, meta: { changes: Number(result.changes) } };
  }
  async first(column) {
    const row = this.db.prepare(this.sql).get(...this.args);
    if (!row) return null;
    return column ? row[column] : { ...row };
  }
  async all() {
    return { success: true, results: this.db.prepare(this.sql).all(...this.args).map((row) => ({ ...row })) };
  }
}

/** D1 em memória, com a mesma interface usada pelo Worker (prepare/bind/run/first/all/batch). */
export function createD1() {
  const db = new DatabaseSync(":memory:");
  for (const file of readdirSync(MIGRATIONS).filter((name) => name.endsWith(".sql")).sort()) {
    db.exec(readFileSync(new URL(file, MIGRATIONS), "utf8"));
  }
  return {
    sqlite: db,
    prepare: (sql) => new Statement(db, sql),
    async batch(statements) {
      db.exec("BEGIN");
      try {
        const results = [];
        for (const statement of statements) results.push(await statement.run());
        db.exec("COMMIT");
        return results;
      } catch (error) {
        db.exec("ROLLBACK");
        throw error;
      }
    }
  };
}

export function newPrivateKeyPem() {
  const { privateKey, publicKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
  return {
    pem: privateKey.export({ type: "pkcs8", format: "pem" }),
    publicKey
  };
}

export function createEnv(overrides = {}) {
  return {
    DB: createD1(),
    ALLOWED_ORIGINS: ALLOWED_ORIGIN,
    ENABLE_BANKING_APP_ID: "app-de-teste",
    BANK_REDIRECT_URL: `${WORKER_URL}/banco/callback`,
    ...overrides
  };
}

/** Chama o Worker e espera também pelo trabalho em segundo plano (ctx.waitUntil). */
export async function call(env, path, { method = "POST", body, origin = ALLOWED_ORIGIN, ip = "203.0.113.7", headers = {} } = {}) {
  const requestHeaders = new Headers({ "Content-Type": "application/json", ...headers });
  if (origin) requestHeaders.set("Origin", origin);
  if (ip) requestHeaders.set("CF-Connecting-IP", ip);
  const request = new Request(WORKER_URL + path, {
    method,
    headers: requestHeaders,
    body: body === undefined ? undefined : typeof body === "string" ? body : JSON.stringify(body)
  });
  const pending = [];
  const response = await worker.fetch(request, env, { waitUntil: (promise) => pending.push(promise) });
  await Promise.all(pending);
  const text = await response.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch (_) {
    json = null;
  }
  return { status: response.status, headers: response.headers, body: json, text };
}

/** Substitui o fetch global (pedidos à Enable Banking) durante um teste. */
export function mockFetch(handler) {
  const original = globalThis.fetch;
  const calls = [];
  globalThis.fetch = async (input, init = {}) => {
    const url = typeof input === "string" ? input : input.url;
    calls.push({ url, init });
    return handler(url, init, calls.length);
  };
  return {
    calls,
    restore() {
      globalThis.fetch = original;
    }
  };
}

export function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}
