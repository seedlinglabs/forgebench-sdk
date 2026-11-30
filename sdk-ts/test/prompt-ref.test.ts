import assert from "node:assert/strict";
import { test } from "node:test";
import { promptRef } from "../dist/index.js";

test("promptRef builds the wire field", () => {
  assert.deepEqual(promptRef("claims-summary", { label: "production", variables: { claim: "C-1" } }), {
    id: "claims-summary",
    variables: { claim: "C-1" },
    label: "production",
  });
  assert.deepEqual(promptRef("k", { version: 3 }), { id: "k", variables: {}, version: 3 });
});

test("chat.create refuses a request with neither messages nor a prompt", async () => {
  const { Forgebench } = await import("../dist/index.js");
  const client = new Forgebench({ baseUrl: "http://127.0.0.1:1", apiKey: "k" });
  await assert.rejects(() => client.chat.create({ model: "m" }), TypeError);
});

// Real HTTP round trip: records each request body the SDK puts on the wire.
async function captureServer() {
  const { createServer } = await import("node:http");
  const bodies: Record<string, unknown>[] = [];
  const server = createServer((req, res) => {
    let raw = "";
    req.on("data", (chunk) => (raw += chunk));
    req.on("end", () => {
      bodies.push(JSON.parse(raw));
      res.writeHead(200, { "content-type": "application/json" });
      res.end(
        JSON.stringify({
          id: "c1",
          object: "chat.completion",
          created: 1,
          model: "m",
          choices: [{ index: 0, message: { role: "assistant", content: "ok" }, finish_reason: "stop" }],
        }),
      );
    });
  });
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  const { port } = server.address() as { port: number };
  return { baseUrl: `http://127.0.0.1:${port}`, bodies, close: () => new Promise((r) => server.close(r)) };
}

test("a prompt-only request sends no messages key", async () => {
  const { Forgebench } = await import("../dist/index.js");
  const srv = await captureServer();
  try {
    const client = new Forgebench({ baseUrl: srv.baseUrl, apiKey: "k", maxRetries: 0 });
    await client.chat.create({ model: "m", prompt: promptRef("claims-summary") });
    assert.equal(srv.bodies.length, 1);
    assert.deepEqual(srv.bodies[0]?.prompt, { id: "claims-summary", variables: {} });
    assert.equal("messages" in srv.bodies[0], false);
  } finally {
    await srv.close();
  }
});

test("an explicit empty messages list with a prompt is sent as given", async () => {
  const { Forgebench } = await import("../dist/index.js");
  const srv = await captureServer();
  try {
    const client = new Forgebench({ baseUrl: srv.baseUrl, apiKey: "k", maxRetries: 0 });
    await client.chat.create({ model: "m", prompt: promptRef("claims-summary"), messages: [] });
    assert.deepEqual(srv.bodies[0]?.messages, []);
  } finally {
    await srv.close();
  }
});

// Only an omitted messages field is refused; an explicit [] goes to the server.
test("an explicit empty messages list without a prompt is sent as given", async () => {
  const { Forgebench } = await import("../dist/index.js");
  const srv = await captureServer();
  try {
    const client = new Forgebench({ baseUrl: srv.baseUrl, apiKey: "k", maxRetries: 0 });
    await client.chat.create({ model: "m", messages: [] });
    assert.equal(srv.bodies.length, 1);
    assert.deepEqual(srv.bodies[0]?.messages, []);
    assert.equal("prompt" in srv.bodies[0], false);
  } finally {
    await srv.close();
  }
});
