/** Idempotency-Key on chat calls (packages/sdk-contract/retry.json `idempotency_key`). */
import { test } from "node:test";
import assert from "node:assert/strict";

import { ConflictError, Forgebench, ForgebenchTimeoutError, IDEMPOTENCY_KEY_HEADER } from "../dist/index.js";

const MSG = { messages: [{ role: "user" as const, content: "x" }] };

function client(replies: Array<Response | (() => Response) | Error>, maxRetries = 2) {
  const keys: Array<string | null> = [];
  const fetchMock: typeof fetch = async (_input, init) => {
    keys.push(new Headers(init?.headers).get(IDEMPOTENCY_KEY_HEADER));
    const r = replies[Math.min(keys.length - 1, replies.length - 1)]!;
    if (r instanceof Error) throw r;
    return typeof r === "function" ? r() : r.clone();
  };
  return { forgebench: new Forgebench({ baseUrl: "http://x", apiKey: "sk_test", fetch: fetchMock, maxRetries }), keys };
}

const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
const ok = () => json({ id: "1", choices: [], usage: {} });
const UUID4 = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;

test("chat is retried on a 5xx and a dropped connection, with the same key each time", async () => {
  const reset = Object.assign(new TypeError("fetch failed"), { cause: { code: "ECONNRESET" } });
  const { forgebench, keys } = client([new Response("{}", { status: 502, headers: { "retry-after": "0" } }), reset, ok()]);
  await forgebench.chat.create(MSG);
  assert.equal(keys.length, 3);
  assert.match(keys[0]!, UUID4);
  assert.deepEqual(new Set(keys).size, 1);
});

test("each logical call gets a new key", async () => {
  const { forgebench, keys } = client([ok()]);
  await forgebench.chat.create(MSG);
  await forgebench.chat.create(MSG);
  assert.equal(keys.length, 2);
  assert.notEqual(keys[0], keys[1]);
});

test("a caller-supplied key is kept, whatever its case, on every retry", async () => {
  const { forgebench, keys } = client([new Response("{}", { status: 503, headers: { "retry-after": "0" } }), ok()]);
  await forgebench.chat.create(MSG, { headers: { "idempotency-key": "mine-1" } });
  assert.deepEqual(keys, ["mine-1", "mine-1"]);
});

test("a stream sends a key and keeps it across retries before it opens", async () => {
  const sse = () => new Response("data: [DONE]\n\n", { status: 200, headers: { "content-type": "text/event-stream" } });
  const { forgebench, keys } = client([new Response("{}", { status: 500, headers: { "retry-after": "0" } }), sse]);
  for await (const _ of forgebench.chat.stream(MSG)) void _;
  assert.equal(keys.length, 2);
  assert.match(keys[0]!, UUID4);
  assert.equal(keys[0], keys[1]);
});

test("an in-flight 409 is retried with the same key after Retry-After", async () => {
  const busy = () =>
    json({ detail: { code: "idempotency_key_in_flight", message: "busy" } }, 409);
  const { forgebench, keys } = client([busy(), ok()]);
  await forgebench.chat.create(MSG);
  assert.equal(keys.length, 2);
  assert.equal(keys[0], keys[1]);
});

test("a completed or reused 409 is never retried, and the error carries the key", async () => {
  for (const code of ["idempotency_key_completed", "idempotency_key_reused"]) {
    const res = new Response(JSON.stringify({ detail: { code, message: code } }), {
      status: 409,
      headers: { "content-type": "application/json", "retry-after": "0" },
    });
    const { forgebench, keys } = client([res, ok()]);
    await assert.rejects(
      forgebench.chat.create(MSG),
      (e: unknown) => e instanceof ConflictError && e.code === code && e.idempotencyKey === keys[0],
    );
    assert.equal(keys.length, 1, code);
  }
});

test("an in-flight 409 past maxRetries surfaces with the key", async () => {
  const busy = () =>
    new Response(JSON.stringify({ detail: { code: "idempotency_key_in_flight", message: "busy" } }), {
      status: 409,
      headers: { "content-type": "application/json", "retry-after": "0" },
    });
  const { forgebench, keys } = client([busy], 1);
  await assert.rejects(
    forgebench.chat.create(MSG, { headers: { "Idempotency-Key": "mine-2" } }),
    (e: unknown) => e instanceof ConflictError && e.code === "idempotency_key_in_flight" && e.idempotencyKey === "mine-2",
  );
  assert.deepEqual(keys, ["mine-2", "mine-2"]);
});

test("a timeout on a keyed call carries the key", async () => {
  const keys: Array<string | null> = [];
  const f: typeof fetch = (_u, init) => {
    keys.push(new Headers(init?.headers).get(IDEMPOTENCY_KEY_HEADER));
    return new Promise((_r, rej) => init!.signal!.addEventListener("abort", () => rej(new Error("abort"))));
  };
  const fb = new Forgebench({ baseUrl: "http://x", apiKey: "sk_test", fetch: f, maxRetries: 0, timeoutMs: 20 });
  await assert.rejects(
    fb.chat.create(MSG),
    (e: unknown) => e instanceof ForgebenchTimeoutError && e.idempotencyKey === keys[0] && !!keys[0],
  );
});

test("a client-wide default Idempotency-Key is never shared: each call mints its own, with one warning", async () => {
  const warnings: unknown[] = [];
  const warn = console.warn;
  console.warn = (...args: unknown[]) => void warnings.push(args);
  try {
    const keys: Array<string | null> = [];
    const f: typeof fetch = async (_u, init) => {
      keys.push(new Headers(init?.headers).get(IDEMPOTENCY_KEY_HEADER));
      return ok();
    };
    const fb = new Forgebench({
      baseUrl: "http://x", apiKey: "sk_test", fetch: f, defaultHeaders: { "idempotency-key": "shared" },
    });
    await fb.chat.create(MSG);
    await fb.chat.create(MSG);
    await fb.chat.create(MSG, { headers: { "Idempotency-Key": "per-call" } });
    assert.match(keys[0]!, UUID4);
    assert.match(keys[1]!, UUID4);
    assert.notEqual(keys[0], keys[1]);
    assert.equal(keys[2], "per-call");
    assert.equal(warnings.length, 1);
  } finally {
    console.warn = warn;
  }
});

test("other requests carry no key", async () => {
  const { forgebench, keys } = client([json([])]);
  await forgebench.agents.list();
  assert.deepEqual(keys, [null]);
});

test("the key falls back to a uuid4 without crypto.randomUUID (Node 18)", async () => {
  const orig = globalThis.crypto.randomUUID;
  Object.defineProperty(globalThis.crypto, "randomUUID", { value: undefined, configurable: true });
  try {
    const { forgebench, keys } = client([ok()]);
    await forgebench.chat.create(MSG);
    await forgebench.chat.create(MSG);
    assert.match(keys[0]!, UUID4);
    assert.notEqual(keys[0], keys[1]);
  } finally {
    Object.defineProperty(globalThis.crypto, "randomUUID", { value: orig, configurable: true });
  }
});

test("without crypto.randomUUID the key still comes from node:crypto, not Math.random", async () => {
  const orig = globalThis.crypto.randomUUID;
  const random = Math.random;
  Object.defineProperty(globalThis.crypto, "randomUUID", { value: undefined, configurable: true });
  Math.random = () => 0.5;
  try {
    const { forgebench, keys } = client([ok()]);
    await forgebench.chat.create(MSG);
    await forgebench.chat.create(MSG);
    assert.match(keys[0]!, UUID4);
    assert.notEqual(keys[0], keys[1]);
  } finally {
    Math.random = random;
    Object.defineProperty(globalThis.crypto, "randomUUID", { value: orig, configurable: true });
  }
});
