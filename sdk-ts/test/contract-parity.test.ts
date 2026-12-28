import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";

import { ForgebenchAPIError, ForgebenchStreamError } from "../dist/errors.js";
import { backoffMs, parseSSE, shouldRetryStatus, Transport } from "../dist/http.js";

const contract = (name: string) => JSON.parse(
  readFileSync(new URL(`../../sdk-contract/${name}.json`, import.meta.url), "utf8"),
);
const errors = contract("errors");

for (const c of errors.status_cases) {
  test(`HTTP ${c.status} classification and retry policy`, async () => {
    const transport = new Transport({
      maxRetries: 0,
      fetch: async () => new Response(null, { status: c.status }),
    });
    await assert.rejects(transport.request("/contract"), (err: unknown) => {
      assert.ok(err instanceof ForgebenchAPIError);
      assert.equal(err.constructor.name, c.types[1]);
      assert.equal(err.status, c.status);
      return true;
    });
    assert.equal(shouldRetryStatus("GET", c.status), c.read_retry);
    assert.equal(shouldRetryStatus("POST", c.status), c.write_retry);
    assert.equal(shouldRetryStatus("POST", c.status, true), c.read_retry);
  });
}

for (const c of errors.body_cases) {
  test(`HTTP error envelope ${c.id}`, async () => {
    const transport = new Transport({
      maxRetries: 0,
      fetch: async () => new Response(
        typeof c.body === "string" ? c.body : JSON.stringify(c.body),
        { status: 403, headers: { "x-request-id": "test-request" } },
      ),
    });
    await assert.rejects(transport.request("/contract"), (err: unknown) => {
      assert.ok(err instanceof ForgebenchAPIError);
      assert.equal(err.code, c.code);
      assert.equal(err.message, `HTTP 403: ${c.message}`);
      assert.deepEqual(err.body, c.body);
      assert.equal(err.requestId, "test-request");
      return true;
    });
  });
}

for (const c of errors.retry_after_cases) {
  test(`Retry-After ${JSON.stringify(c.header)}`, () => {
    const delay = backoffMs(1, c.header);
    if (c.seconds === null) assert.ok(delay >= 500 && delay <= 1000);
    else assert.equal(delay, c.seconds * 1000);
  });
}

for (const c of contract("streaming").cases) {
  test(`SSE ${c.id}`, async () => {
    const encoder = new TextEncoder();
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        for (const chunk of c.chunks) controller.enqueue(encoder.encode(chunk));
        controller.close();
      },
    });
    const events: unknown[] = [];
    const read = async () => {
      for await (const data of parseSSE(new Response(body), { requireTerminal: c.require_terminal })) {
        events.push(JSON.parse(data));
      }
    };
    if (c.error) {
      await assert.rejects(read(), (err: unknown) => {
        assert.ok(err instanceof ForgebenchStreamError);
        assert.equal(err.code, c.error);
        if (c.message) assert.equal(err.message, c.message);
        return true;
      });
    } else {
      await read();
    }
    assert.deepEqual(events, c.events);
  });
}
