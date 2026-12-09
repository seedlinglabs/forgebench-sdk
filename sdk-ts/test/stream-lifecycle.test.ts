import assert from "node:assert/strict";
import { EventEmitter, getEventListeners, once } from "node:events";
import { createServer } from "node:http";
import { test } from "node:test";
import type { TestContext } from "node:test";
import { setImmediate, setTimeout } from "node:timers/promises";

import { Forgebench, ForgebenchConnectionError } from "../dist/index.js";

async function serveStream(t: TestContext) {
  let requests = 0;
  const events = new EventEmitter();
  const closed = once(events, "responseClosed");
  const server = createServer((req, res) => {
    requests++;
    req.resume();
    res.on("close", () => events.emit("responseClosed"));
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    res.write('data: {"type":"delta","choices":[{"delta":{"content":"hi"}}]}\n\n');
  });
  t.after(() => {
    server.closeAllConnections();
    server.close();
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const address = server.address();
  assert(address && typeof address === "object");
  return {
    client: new Forgebench({ baseUrl: `http://127.0.0.1:${address.port}`, apiKey: "sk_test", maxRetries: 2 }),
    closed,
    count: () => requests,
  };
}

test("chat SSE stays open after the response-header timeout interval", { timeout: 3_000 }, async () => {
  const encoder = new TextEncoder();
  const body = new TransformStream<Uint8Array, Uint8Array>();
  const writer = body.writable.getWriter();
  const client = new Forgebench({
    baseUrl: "http://control-plane.test",
    apiKey: "sk_test",
    fetch: async (_input, init) => {
      assert(init?.signal);
      const signal = init.signal;
      signal.addEventListener("abort", () => {
        void writer.abort(signal.reason).catch(() => undefined);
      });
      return new Response(body.readable);
    },
  });
  const stream = client.chat.stream({ messages: [{ role: "user", content: "hi" }] }, { timeoutMs: 20 });
  const first = stream.next();
  await writer.write(encoder.encode('data: {"choices":[{"delta":{"content":"hi"}}]}\n\n'));
  assert.equal((await first).value?.choices[0]?.delta.content, "hi");

  const next = stream.next();
  await setTimeout(50);
  await writer.write(encoder.encode("data: [DONE]\n\n"));
  assert.equal((await next).done, true);
});

for (const resource of ["chat", "agent"] as const) {
  test(`${resource} abort cancels a pending SSE read after the first event without replay`, { timeout: 3_000 }, async (t) => {
    const { client, closed, count } = await serveStream(t);
    const controller = new AbortController();
    const stream = resource === "chat"
      ? client.chat.stream({ messages: [{ role: "user", content: "hi" }] }, { signal: controller.signal })
      : client.agents.run("agent", { message: "hi", stream: true }, { signal: controller.signal });
    assert.equal((await stream.next()).done, false);

    const pending = stream.next();
    await setImmediate();
    const reason = new Error("caller canceled");
    controller.abort(reason);
    await assert.rejects(pending, (error: unknown) =>
      error instanceof ForgebenchConnectionError && error.cause === reason,
    );
    await closed;
    assert.equal(count(), 1);
  });

  test(`${resource} abort cancels a pending SSE read when an earlier listener stops propagation`, { timeout: 3_000 }, async (t) => {
    const { client, closed, count } = await serveStream(t);
    const controller = new AbortController();
    controller.signal.addEventListener("abort", (event) => event.stopImmediatePropagation());
    const stream = resource === "chat"
      ? client.chat.stream({ messages: [{ role: "user", content: "hi" }] }, { signal: controller.signal })
      : client.agents.run("agent", { message: "hi", stream: true }, { signal: controller.signal });
    assert.equal((await stream.next()).done, false);

    const pending = stream.next();
    await setImmediate();
    const reason = new Error("caller canceled");
    controller.abort(reason);
    await assert.rejects(pending, (error: unknown) =>
      error instanceof ForgebenchConnectionError && error.cause === reason,
    );
    await closed;
    assert.equal(count(), 1);
  });

  test(`${resource} early return waits for response body cleanup`, { timeout: 3_000 }, async () => {
    const events = new EventEmitter();
    const cancelStarted = once(events, "cancel");
    let finishCancel: () => void = () => undefined;
    const cleanup = new Promise<void>((resolve) => { finishCancel = resolve; });
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(new TextEncoder().encode(
          'data: {"type":"delta","choices":[{"delta":{"content":"hi"}}]}\n\n',
        ));
      },
      cancel() {
        events.emit("cancel");
        return cleanup;
      },
    });
    const client = new Forgebench({ apiKey: "sk_test", fetch: async () => new Response(body) });
    const stream = resource === "chat"
      ? client.chat.stream({ messages: [{ role: "user", content: "hi" }] })
      : client.agents.run("agent", { message: "hi", stream: true });
    assert.equal((await stream.next()).done, false);
    let settled = false;
    const returned = stream.return().then((value) => { settled = true; return value; });
    try {
      await cancelStarted;
      await setImmediate();
      assert.equal(settled, false);
    } finally {
      finishCancel();
      await returned;
    }
    assert.equal(body.locked, false);
  });

  test(`${resource} abort interrupts pending body cleanup`, { timeout: 3_000 }, async () => {
    const controller = new AbortController();
    const events = new EventEmitter();
    const cancelStarted = once(events, "cancel");
    let finishCancel: () => void = () => undefined;
    const cleanup = new Promise<void>((resolve) => { finishCancel = resolve; });
    const body = new ReadableStream<Uint8Array>({
      start(source) {
        source.enqueue(new TextEncoder().encode("data: [DONE]\n\n"));
      },
      cancel() {
        events.emit("cancel");
        return cleanup;
      },
    });
    const client = new Forgebench({ apiKey: "sk_test", fetch: async () => new Response(body) });
    const { signal } = controller;
    const stream = resource === "chat"
      ? client.chat.stream({ messages: [{ role: "user", content: "hi" }] }, { signal })
      : client.agents.run("agent", { message: "hi", stream: true }, { signal });
    const pending = stream.next().then(
      () => "finished",
      (error: unknown) => error instanceof ForgebenchConnectionError ? error.cause : error,
    );
    const reason = new Error("caller canceled during body cleanup");
    try {
      await cancelStarted;
      controller.abort(reason);
      assert.equal(await Promise.race([pending, setTimeout(250, "still pending")]), reason);
      assert.equal(body.locked, false);
    } finally {
      finishCancel();
      await pending;
    }
  });

  test(`${resource} legacy abort removes its listener while the iterator is paused`, { timeout: 3_000 }, async (t) => {
    // Node releases predating AbortSignal.any must also recover suppressed events.
    const descriptor = Object.getOwnPropertyDescriptor(AbortSignal, "any");
    assert(descriptor);
    t.after(() => { Object.defineProperty(AbortSignal, "any", descriptor); });
    Object.defineProperty(AbortSignal, "any", { value: undefined });
    const controller = new AbortController();
    const { signal } = controller;
    const stopPropagation = (event: Event) => event.stopImmediatePropagation();
    signal.addEventListener("abort", stopPropagation);
    const events = new EventEmitter();
    const canceled = once(events, "cancel");
    const body = new ReadableStream<Uint8Array>({
      start(source) {
        source.enqueue(new TextEncoder().encode(
          'data: {"type":"delta","choices":[{"delta":{"content":"hi"}}]}\n\n',
        ));
      },
      cancel() { events.emit("cancel"); },
    });
    const client = new Forgebench({ apiKey: "sk_test", fetch: async () => new Response(body) });
    const stream = resource === "chat"
      ? client.chat.stream({ messages: [{ role: "user", content: "hi" }] }, { signal })
      : client.agents.run("agent", { message: "hi", stream: true }, { signal });
    try {
      assert.equal((await stream.next()).done, false);
      controller.abort();
      assert.equal(await Promise.race([canceled.then(() => "canceled"), setTimeout(250, "still pending")]), "canceled");
      assert.deepEqual(getEventListeners(signal, "abort"), [stopPropagation]);
    } finally {
      await stream.return();
    }
  });
}
