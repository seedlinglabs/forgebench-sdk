/**
 * Every SDK method, checked against the server's route list (packages/route-contract/routes.json).
 * The list is not copied to the public SDK repository, so these tests skip there.
 */

import { test } from "node:test";
import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";

import { ControlUrlRequiredError, FeatureNotOnDataPlaneError, Forgebench } from "../dist/index.js";

const CONTRACT = new URL("../../route-contract/routes.json", import.meta.url);
const skip = !existsSync(CONTRACT) && "the route list is not shipped with the public SDKs";
const PLANE = "https://plane.internal.test";
const CONTROL = "https://control.test";
const MESSAGES = [{ role: "user" as const, content: "hi" }];

type Call = (c: Forgebench) => unknown;
/** A streaming method sends nothing until it is read. */
const drain = async (stream: AsyncIterable<unknown>) => {
  for await (const _ of stream) break;
};
const TASK = { model: "m", messages: MESSAGES };

// One call per public method; a method missing here fails "every method is listed".
const CALLS: Record<string, Call | Call[]> = {
  "chat.create": (c) => c.chat.create(TASK),
  "chat.stream": (c) => drain(c.chat.stream(TASK)),
  "chat.streamToText": (c) => c.chat.streamToText(TASK),
  "agents.create": (c) => c.agents.create({ name: "n" } as never),
  "agents.register": (c) => c.agents.register({ name: "n" } as never),
  "agents.list": (c) => c.agents.list(),
  "agents.environments": (c) => c.agents.environments("x1"),
  "agents.addToEnvironment": (c) => c.agents.addToEnvironment("x1", { environment: "qa" }),
  "agents.promote": (c) => c.agents.promote("x1", { to: "prod" }),
  "agents.retrieve": (c) => c.agents.retrieve("x1"),
  "agents.run": [
    (c) => c.agents.run("x1", { message: "hi" }),
    (c) => drain(c.agents.run("x1", { message: "hi", stream: true })),
  ],
  "agents.call": (c) => c.agents.call("x1", { text: "hi" }),
  "agents.getTask": (c) => c.agents.getTask("x1", "t1"),
  "agents.cancelTask": (c) => c.agents.cancelTask("x1", "t1"),
  "agents.nextTask": (c) => c.agents.nextTask(),
  "agents.reply": (c) => c.agents.reply("t1", { state: "completed" } as never),
  "agents.serve": (c) => c.agents.serve(() => "ok", { maxTasks: 1 }),
  "runs.create": [
    (c) => c.runs.create({ model: "m", input: {} }),
    (c) => c.runs.create({ model: "m", input: {}, deployment_id: "d1", deployment_version_id: "v1" } as never),
  ],
  "runs.retrieve": (c) => c.runs.retrieve("x1"),
  "runs.waitForCompletion": (c) => c.runs.waitForCompletion("x1", { timeoutMs: 1 }),
  "keys.create": (c) => c.keys.create({ name: "n" } as never),
  "keys.list": (c) => c.keys.list(),
  "keys.revoke": (c) => c.keys.revoke("x1"),
  "deployments.create": (c) => c.deployments.create({} as never),
  "deployments.setVersionPolicy": (c) => c.deployments.setVersionPolicy("x1", true),
  "deployments.list": (c) => c.deployments.list(),
  "deployments.retrieve": (c) => c.deployments.retrieve("x1"),
  "audit.list": (c) => c.audit.list(),
  "metering.summary": (c) => c.metering.summary(),
  "workflows.list": (c) => c.workflows.list(),
  "workflows.get": (c) => c.workflows.get("w"),
  "workflows.checks": (c) => c.workflows.checks("w"),
  "workflows.placeEnvironment": (c) => c.workflows.placeEnvironment("w", "qa"),
  "workflows.promote": (c) => c.workflows.promote("w", { from: "qa", to: "prod" }),
  "workflows.register": (c) => c.workflows.register({ name: "n", steps: [] } as never),
  "workflows.suggestions": (c) => c.workflows.suggestions(),
  "workflows.acceptSuggestion": (c) => c.workflows.acceptSuggestion("f"),
  "workflows.dismissSuggestion": (c) => c.workflows.dismissSuggestion("f"),
  "workflows.update": (c) => c.workflows.update("w", { name: "n" }),
  "workflows.archive": (c) => c.workflows.archive("w"),
  "workflows.addStep": (c) => c.workflows.addStep("w", { name: "s" }),
  "workflows.removeStep": (c) => c.workflows.removeStep("w", "s"),
  "workflows.addEdge": (c) => c.workflows.addEdge("w", { from: "a", to: "b", kind: "task" }),
  "workflows.removeEdge": (c) => c.workflows.removeEdge("w", "e1"),
  "environments.list": (c) => c.environments.list(),
  "environments.create": (c) => c.environments.create({ name: "n" }),
  "environments.update": (c) => c.environments.update("qa", { name: "n" }),
  "environments.reorder": (c) => c.environments.reorder(["qa"]),
  "environments.delete": (c) => c.environments.delete("qa"),
  "skills.list": (c) => c.skills.list(),
  "skills.get": (c) => c.skills.get("s"),
  // The second request answers "no such skill", to reach the routes that create one.
  "skills.createVersion": (c) => c.skills.createVersion("s", { skillMd: "b", description: "d" }),
  "skills.setLabels": (c) => c.skills.setLabels("s", 1, ["production"]),
  "agentTools.list": (c) => c.agentTools.list(),
  "agentTools.openaiSchema": (c) => c.agentTools.openaiSchema(),
  "agentTools.report": (c) => c.agentTools.report({ callId: "c", toolName: "t" } as never),
  "agentTools.dispatch": (c) =>
    c.agentTools.dispatch([{ id: "1", function: { name: "t", arguments: "{}" } }] as never, () => "ok", { callId: "c" } as never),
  "audio.transcriptions.create": (c) => c.audio.transcriptions.create({ file: new Blob(["x"]), model: "m" } as never),
  "audio.speech.create": (c) => c.audio.speech.create({ model: "m", input: "hi", voice: "v" }),
  "voice.policy.get": (c) => c.voice.policy.get(),
  "voice.policy.update": (c) => c.voice.policy.update({}),
  "voice.assets.list": (c) => c.voice.assets.list(),
  "voice.assets.create": (c) => c.voice.assets.create({} as never),
  "voice.assets.update": (c) => c.voice.assets.update("x1", {}),
  "voice.assets.revoke": (c) => c.voice.assets.revoke("x1"),
  "voice.consents.list": (c) => c.voice.consents.list(),
  "voice.consents.create": (c) => c.voice.consents.create({} as never),
  "voice.consents.revoke": (c) => c.voice.consents.revoke("x1"),
  whoami: (c) => c.whoami(),
  health: (c) => c.health(),
};

// Enough of every shape that a method with two requests reaches the second.
const REPLY = { id: "x1", skill_id: "k1", version: 1, name: "n", repository: "default", install_name: "n",
  state: "completed", status: "succeeded", tools: [] };

function routes() {
  const listed = JSON.parse(readFileSync(CONTRACT, "utf8")).routes as Record<string, string>;
  const list = Object.entries(listed).map(([key, side]) => {
    const [method = "", template = ""] = key.split(" ");
    const pattern = template.replace(/[.]/g, "\\.").replace(/\{[^}]*:path\}/g, ".+").replace(/\{[^}]*\}/g, "[^/]+");
    return { method, pattern: new RegExp(`^${pattern}$`), params: template.split("{").length, side };
  });
  // A literal segment beats a parameter: /v1/agents/me/... before /v1/agents/{id}.
  return list.sort((a, b) => a.params - b.params);
}

const FEATURE_SIDES = ["agent_tasks", "agent_runs"];

function sideOf(method: string, path: string, listed = false): string {
  const route = routes().find((r) => r.method === method && r.pattern.test(path));
  assert.ok(route, `${method} ${path} is not a route the server has`);
  if (!FEATURE_SIDES.includes(route.side)) return route.side;
  if (listed) return "data";
  // The stub plane lists no features, so tasks and runs are not there; one already held is read from control.
  return method === "GET" && !path.endsWith("/next") ? "control" : "not_on_plane";
}

/** The requests a method made and the local error it raised, if any. */
async function send(name: string, call: Call, plane: boolean, listed = false) {
  const seen: { method: string; url: URL }[] = [];
  let missing = name === "skills.createVersion";
  const fetchMock: typeof fetch = async (input, init) => {
    const url = new URL(String(input));
    if (url.pathname === "/health" && name !== "health") {
      return new Response(JSON.stringify({ own_data_plane: plane, features: listed ? FEATURE_SIDES : [] }), { status: 200 });
    }
    seen.push({ method: init?.method ?? "GET", url });
    if (missing && url.pathname.endsWith("/skills/resolve")) {
      missing = false;
      return new Response("", { status: 404 });
    }
    return new Response(JSON.stringify(REPLY), { status: 200 });
  };
  const forgebench = new Forgebench({
    apiKey: "sk", fetch: fetchMock, maxRetries: 0, tracing: { enabled: false },
    ...(plane ? { baseUrl: PLANE, controlUrl: CONTROL } : { baseUrl: CONTROL }),
  });
  try {
    await call(forgebench);
  } catch (error) {
    // The stub reply need not parse; the requests are what is checked.
    if (error instanceof ControlUrlRequiredError || error instanceof FeatureNotOnDataPlaneError) {
      return { seen, error };
    }
  }
  return { seen, error: undefined };
}

for (const [name, calls] of Object.entries(CALLS)) {
  for (const [i, call, listed] of [calls].flat().flatMap((c, n) => [[n, c, false], [n, c, true]] as const)) {
    test(`${name} #${i} goes to the side the route list says (features ${listed ? "on" : "off"})`, { skip }, async () => {
      // Without a plane: record which routes the method uses, all of them on the one address.
      const without = await send(name, call, false);
      assert.ok(without.seen.length > 0);
      assert.deepEqual([...new Set(without.seen.map((r) => r.url.host))], ["control.test"]);
      const sides = without.seen.map((r) => sideOf(r.method, r.url.pathname, listed));

      const onPlane = await send(name, call, true, listed);
      if (sides.includes("not_on_plane")) {
        assert.ok(onPlane.error instanceof FeatureNotOnDataPlaneError);
        assert.equal(onPlane.seen.length, 0);
        return;
      }
      assert.equal(onPlane.error, undefined);
      assert.deepEqual(
        onPlane.seen.map((r) => [r.url.pathname, r.url.host]),
        without.seen.map((r, n) => [r.url.pathname, sides[n] === "control" ? "control.test" : "plane.internal.test"]),
      );
    });
  }
}

test("the skills hook manifest and trace batches are on the expected side", { skip }, () => {
  assert.equal(sideOf("GET", "/v1/skills/agent-manifest"), "control");
  assert.equal(sideOf("POST", "/v1/observations/batch"), "data");
});

test("every method is listed", () => {
  const forgebench = new Forgebench({ apiKey: "sk", tracing: { enabled: false } });
  const found: string[] = ["whoami", "health"];
  const walk = (object: object, prefix: string) => {
    const prototype = Object.getPrototypeOf(object) as Record<string, unknown>;
    for (const name of Object.getOwnPropertyNames(prototype)) {
      const method = Object.getOwnPropertyDescriptor(prototype, name)!.value;
      // TypeScript's private methods are ordinary at run time.
      if (name !== "constructor" && typeof method === "function" && !["streamRun", "heartbeat"].includes(name)) found.push(prefix + name);
    }
    for (const [name, value] of Object.entries(object)) {
      if (!["transport", "tracer", "chatResource"].includes(name) && value && typeof value === "object" && Object.getPrototypeOf(value) !== Object.prototype) {
        walk(value, `${prefix}${name}.`);
      }
    }
  };
  for (const [name, value] of Object.entries(forgebench)) {
    if (!["transport", "tracer"].includes(name)) walk(value as object, `${name}.`);
  }
  const listed = new Set(Object.keys(CALLS));
  assert.deepEqual(
    { unlisted: found.filter((n) => !listed.has(n)), gone: [...listed].filter((n) => !found.includes(n)) },
    { unlisted: [], gone: [] },
  );
});
