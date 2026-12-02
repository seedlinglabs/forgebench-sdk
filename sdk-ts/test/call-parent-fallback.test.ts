/**
 * Implicit parent of agents.call() on a runtime WITHOUT AsyncLocalStorage (browsers, edge, old Node).
 * The plain-variable fallback cannot tell concurrent handlers apart, so no implicit parent is sent
 * (never another task's); an explicit parentCallId still goes through. Own file: the context store is
 * chosen at module load and node:test runs each file in its own process.
 */
import { test } from "node:test";
import assert from "node:assert/strict";
// Hide AsyncLocalStorage before the SDK loads, as a browser or edge runtime would.
(process as { getBuiltinModule?: unknown }).getBuiltinModule = undefined;
const { Forgebench } = await import("../dist/index.js");

const taskFor = (id: string, callId: string) => ({
  id, context_id: id, call_id: callId, status: { state: "working" },
  input: { message: { role: "user", parts: [{ text: "go" }] } },
  delivery: "pull", created_at: "2026-11-10T00:00:00Z", updated_at: "2026-11-10T00:00:00Z",
});

test("concurrent handlers never send another task's call id; explicit parent still works", async () => {
  const queue = [taskFor("t-a", "call-A"), taskFor("t-b", "call-B")];
  const parents = new Map<string, string | null>();
  const fetchMock: typeof fetch = async (input, init) => {
    const url = String(input);
    const json = (body: unknown) => new Response(JSON.stringify(body), { status: 200, headers: { "content-type": "application/json" } });
    if (url.includes("/me/tasks/next")) return queue.length ? json(queue.shift()) : new Response(null, { status: 204 });
    if (new URL(url).pathname.endsWith("/callee/tasks")) {
      parents.set(JSON.parse(String(init?.body)).message.parts[0].text, new Headers(init?.headers).get("X-Parent-Call"));
      return json(taskFor("child", "child"));
    }
    return json({ ...taskFor("x", "x"), status: { state: "completed" } });
  };
  const client = new Forgebench({ apiKey: "fixture-key", fetch: fetchMock, maxRetries: 0 });
  const handler = async (task: { call_id?: string }) => {
    const mine = task.call_id === "call-A" ? "from-A" : "from-B";
    await new Promise((r) => setTimeout(r, task.call_id === "call-A" ? 60 : 10));
    await client.agents.call("callee", { text: mine, wait: 0 });
    await client.agents.call("callee", { text: `${mine}-explicit`, wait: 0, parentCallId: "explicit-parent" });
    return "ok";
  };
  await Promise.all([
    client.agents.serve(handler as never, { maxTasks: 1, heartbeat: 60, wait: 0 }),
    client.agents.serve(handler as never, { maxTasks: 1, heartbeat: 60, wait: 0 }),
  ]);
  assert.equal(parents.get("from-A"), null);
  assert.equal(parents.get("from-B"), null);
  assert.equal(parents.get("from-A-explicit"), "explicit-parent");
  assert.equal(parents.get("from-B-explicit"), "explicit-parent");
});
