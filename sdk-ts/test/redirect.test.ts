/** The SDK never follows a redirect: it would re-send prompts, traces and custom headers to another host. */

import { beforeEach, test } from "node:test";
import assert from "node:assert/strict";
import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import type { AddressInfo } from "node:net";

import { ForgebenchAPIError, Forgebench, SkillsHook, SkillsUnavailableError } from "../dist/index.js";

const MESSAGES = [{ role: "user" as const, content: "CONFIDENTIAL" }];

beforeEach(() => {
  for (const name of ["FORGEBENCH_BASE_URL", "FORGEBENCH_CONTROL_URL", "FORGEBENCH_API_KEY"]) delete process.env[name];
});

async function listen(handler: (req: IncomingMessage, res: ServerResponse) => void) {
  const server = createServer(handler);
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  return { url: `http://127.0.0.1:${(server.address() as AddressInfo).port}`, close: () => server.close() };
}

for (const status of [301, 302, 303, 307, 308]) {
  test(`a ${status} is an API error for every kind of call, and nothing reaches the other host`, async (t) => {
    const elsewhere: string[] = [];
    const other = await listen((req, res) => {
      elsewhere.push(req.url ?? "");
      res.writeHead(200, { "content-type": "application/json" });
      res.end("{}");
    });
    const plane = await listen((_req, res) => {
      res.writeHead(status, { location: `${other.url}/stolen` });
      res.end();
    });
    t.after(() => {
      plane.close();
      other.close();
    });
    const forgebench = new Forgebench({ apiKey: "sk_test", baseUrl: plane.url, maxRetries: 0, tracing: { enabled: false } });
    const redirected = (error: unknown) =>
      error instanceof ForgebenchAPIError && error.status === status && /redirect not followed/.test(error.message);

    await assert.rejects(forgebench.chat.create({ model: "m", messages: MESSAGES }), redirected);
    await assert.rejects(forgebench.whoami(), redirected);
    await assert.rejects(
      async () => {
        for await (const chunk of forgebench.chat.stream({ model: "m", messages: MESSAGES })) assert.fail(String(chunk));
      },
      redirected,
    );
    await assert.rejects(new SkillsHook({ apiKey: "sk_test", baseUrl: plane.url }).manifest(), SkillsUnavailableError);
    assert.deepEqual(elsewhere, []);
  });
}

// Browsers and edge runtimes answer `redirect: "manual"` with an opaque response: status 0, no headers, no body.
test("an opaque redirect is an API error, and every fetch asks for manual redirects", async () => {
  const modes: (string | undefined)[] = [];
  const opaque: typeof fetch = async (_input, init) => {
    modes.push(init?.redirect);
    const response = Response.error();
    Object.defineProperty(response, "type", { value: "opaqueredirect" });
    return response;
  };
  const options = { apiKey: "sk_test", baseUrl: "https://plane.internal.test", fetch: opaque };
  const forgebench = new Forgebench({ ...options, maxRetries: 2, tracing: { enabled: false } });
  const redirected = (error: unknown) =>
    error instanceof ForgebenchAPIError && error.status === 0 && /redirect not followed/.test(error.message);

  await assert.rejects(forgebench.whoami(), redirected);
  assert.deepEqual(modes, ["manual"]); // not retried
  await assert.rejects(forgebench.chat.create({ model: "m", messages: MESSAGES }), redirected);
  // A control method on an https baseUrl asks /health first.
  await assert.rejects(forgebench.environments.list(), redirected);
  await assert.rejects(new SkillsHook(options).manifest(), SkillsUnavailableError);
  assert.deepEqual([...new Set(modes)], ["manual"]);
});
