/** An app with a data plane has two addresses (FB-2193): baseUrl (the plane) and controlUrl. */

import { beforeEach, test } from "node:test";
import assert from "node:assert/strict";

import {
  BaseUrlRequiredError,
  ControlUrlRequiredError,
  FeatureNotOnDataPlaneError,
  Forgebench,
  PermissionDeniedError,
  SkillsHook,
  WorkspaceOnDataPlaneError,
  type ForgebenchOptions,
} from "../dist/index.js";

const PLANE = "https://plane.internal.test";
const CONTROL = "https://control.test";
const MESSAGES = [{ role: "user" as const, content: "hi" }];

beforeEach(() => {
  for (const name of ["FORGEBENCH_BASE_URL", "FORGEBENCH_CONTROL_URL", "FORGEBENCH_API_KEY"]) delete process.env[name];
});

const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });

/** Records every request. PLANE says it is a data plane; no other address does. */
function server(reply: () => Response = () => json({}), health?: () => Response) {
  const calls: string[] = [];
  const auth: (string | null)[] = [];
  const fetchMock: typeof fetch = async (input, init) => {
    const url = new URL(String(input));
    calls.push(`${init?.method ?? "GET"} ${url.host}${url.pathname}`);
    auth.push(new Headers(init?.headers).get("authorization"));
    if (url.pathname === "/health") {
      return health ? health() : json({ status: "ok", own_data_plane: url.host === "plane.internal.test" });
    }
    return reply();
  };
  return { calls, auth, fetch: fetchMock };
}

const client = (s: ReturnType<typeof server>, options: ForgebenchOptions = {}) =>
  new Forgebench({ apiKey: "sk_test", fetch: s.fetch, maxRetries: 0, tracing: { enabled: false }, ...options });

for (const fromEnv of [false, true]) {
  test(`control methods use controlUrl and the rest use baseUrl (${fromEnv ? "environment" : "options"})`, async () => {
    const s = server();
    if (fromEnv) {
      process.env.FORGEBENCH_API_KEY = "sk_env";
      process.env.FORGEBENCH_BASE_URL = PLANE;
      process.env.FORGEBENCH_CONTROL_URL = CONTROL;
    }
    const forgebench = fromEnv
      ? new Forgebench({ fetch: s.fetch, maxRetries: 0, tracing: { enabled: false } })
      : client(s, { baseUrl: PLANE, controlUrl: CONTROL });
    await forgebench.environments.list();
    await forgebench.keys.list();
    await forgebench.chat.create({ model: "m", messages: MESSAGES });
    await forgebench.agentTools.list().catch(() => undefined);
    await forgebench.whoami();
    await forgebench.health();
    assert.deepEqual(s.calls, [
      "GET control.test/v1/environments",
      "GET control.test/v1/keys",
      "POST plane.internal.test/v1/chat/completions",
      "GET plane.internal.test/v1/agent-tools",
      "GET plane.internal.test/v1/auth/whoami",
      "GET plane.internal.test/health",
    ]);
    assert.deepEqual([...new Set(s.auth.slice(0, 5))], [fromEnv ? "Bearer sk_env" : "Bearer sk_test"]);
  });
}

test("options win over the environment, and a token is never replaced by the environment key", async () => {
  process.env.FORGEBENCH_API_KEY = "sk_env";
  process.env.FORGEBENCH_BASE_URL = "https://env-base.test";
  process.env.FORGEBENCH_CONTROL_URL = "https://env-control.test";
  const s = server();
  const forgebench = new Forgebench({ token: "jwt", baseUrl: PLANE, controlUrl: CONTROL, fetch: s.fetch });
  await forgebench.environments.list();
  assert.deepEqual(s.calls, ["GET control.test/v1/environments"]);
  assert.deepEqual(s.auth, ["Bearer jwt"]);
});

test("without any key the constructor still refuses", () => {
  assert.throws(() => new Forgebench(), /apiKey/);
});

test("on a plane without controlUrl a control method is never sent", async () => {
  const s = server();
  const forgebench = client(s, { baseUrl: PLANE, defaultHeaders: { Authorization: "Bearer proxy" } });
  await assert.rejects(forgebench.keys.list(), (error: unknown) => {
    assert.ok(error instanceof ControlUrlRequiredError);
    assert.match(error.message, /controlUrl.*FORGEBENCH_CONTROL_URL/);
    return true;
  });
  await assert.rejects(forgebench.environments.list(), ControlUrlRequiredError);
  // One keyless check of the address, once per client; the calls themselves never left.
  assert.deepEqual(s.calls, ["GET plane.internal.test/health"]);
  assert.deepEqual(s.auth, [null]);
});

test("runs and agent tasks are not sent from a plane", async () => {
  for (const options of [{ baseUrl: PLANE, controlUrl: CONTROL }, { baseUrl: PLANE }]) {
    const s = server();
    const forgebench = client(s, options);
    for (const call of [
      () => forgebench.runs.create({ model: "m", input: {} }),
      // carries content: never to the control plane
      async () => forgebench.agents.run("a1", { message: "a prompt" }),
      async () => {
        for await (const _ of forgebench.agents.run("a1", { message: "a prompt", stream: true })) break;
      },
      () => forgebench.agents.call("billing", { text: "hi" }),
      () => forgebench.agents.cancelTask("billing", "t1"),
      () => forgebench.agents.nextTask(),
      () => forgebench.agents.serve(() => "ok", { maxTasks: 1 }),
    ]) {
      await assert.rejects(call(), (error: unknown) =>
        error instanceof FeatureNotOnDataPlaneError && error.code === "feature_not_on_data_plane" &&
        error.message.includes("not available on your own deployment yet"));
    }
    assert.deepEqual(s.calls, ["GET plane.internal.test/health"]);
  }
});

test("reading a run or task goes to the control plane, which already holds it", async () => {
  const s = server();
  const both = client(s, { baseUrl: PLANE, controlUrl: CONTROL });
  await both.runs.retrieve("r1");
  await both.agents.getTask("billing", "t1");
  assert.deepEqual(s.calls.map((c) => c.split("?")[0]), [
    "GET control.test/v1/runs/r1",
    "GET control.test/v1/agents/billing/tasks/t1",
  ]);
  const alone = server();
  await assert.rejects(client(alone, { baseUrl: PLANE }).runs.retrieve("r1"), ControlUrlRequiredError);
  assert.deepEqual(alone.calls, ["GET plane.internal.test/health"]);
});

for (const [name, baseUrl] of [["default", undefined], ["explicit", "https://api.forgebench.ai/"], ["http", "http://localhost:8000"]] as const) {
  test(`an address that cannot be a plane costs no extra request (${name})`, async () => {
    const s = server();
    const forgebench = client(s, { baseUrl });
    await forgebench.environments.list();
    await forgebench.environments.list();
    assert.equal(s.calls.length, 2);
    assert.ok(s.calls.every((call) => call.endsWith("/v1/environments")));
  });
}

test("another https address is checked once, only before a control method", async () => {
  const s = server();
  const forgebench = client(s, { baseUrl: "https://self-hosted.test" });
  await forgebench.chat.create({ model: "m", messages: MESSAGES });
  await forgebench.environments.list();
  await forgebench.environments.list();
  assert.deepEqual(s.calls, [
    "POST self-hosted.test/v1/chat/completions",
    "GET self-hosted.test/health",
    "GET self-hosted.test/v1/environments",
    "GET self-hosted.test/v1/environments",
  ]);
});

test("an address that cannot be checked behaves as before, and is asked again", async () => {
  const answers = [() => { throw new Error("no route"); }, () => json({}, 503), () => json({ own_data_plane: true })];
  const s = server(() => json({}), () => answers.shift()!());
  const forgebench = client(s, { baseUrl: PLANE });
  await forgebench.environments.list();
  await forgebench.environments.list();
  await assert.rejects(forgebench.environments.list(), ControlUrlRequiredError);
  assert.equal(s.calls.filter((call) => call.endsWith("/v1/environments")).length, 2);
});

test("the same address twice is no plane", async () => {
  const s = server();
  await client(s, { baseUrl: CONTROL, controlUrl: `${CONTROL}/` }).runs.retrieve("r1");
  assert.deepEqual(s.calls, ["GET control.test/v1/runs/r1"]);
});

test("traces go to baseUrl", async () => {
  const s = server();
  const forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL, tracing: {} });
  forgebench.startObservation("step").end();
  await forgebench.shutdown();
  assert.deepEqual(s.calls, ["POST plane.internal.test/v1/observations/batch"]);
});

for (const [name, body] of [
  ["detail", { detail: { code: "workspace_on_data_plane", data_plane_origin: PLANE, message: "Use your plane." } }],
  ["openai", { error: { code: "workspace_on_data_plane", data_plane_origin: PLANE, message: "Use your plane." } }],
  ["flat", { detail: "Use your plane.", code: "workspace_on_data_plane", data_plane_origin: PLANE }],
] as const) {
  test(`a refusal names the plane and is not followed (${name})`, async () => {
    const s = server(() => json(body, 403));
    const forgebench = client(s, { baseUrl: CONTROL, maxRetries: 2 });
    const refused = (error: unknown) => {
      assert.ok(error instanceof WorkspaceOnDataPlaneError && error instanceof PermissionDeniedError);
      assert.equal(error.dataPlaneOrigin, PLANE);
      assert.equal(error.message, "HTTP 403: Use your plane.");
      return true;
    };
    await assert.rejects(forgebench.chat.create({ model: "m", messages: MESSAGES }), refused);
    await assert.rejects(forgebench.chat.stream({ model: "m", messages: MESSAGES })[Symbol.asyncIterator]().next(), refused);
    assert.deepEqual(s.calls, Array(2).fill("POST control.test/v1/chat/completions"));
  });
}

test("the skills hook reads the manifest from controlUrl", async () => {
  const manifest = { agent_id: "a1", etag: "e", enforcement: "off", skills: [] };
  const s = server(() => json(manifest));
  process.env.FORGEBENCH_API_KEY = "sk_env";
  process.env.FORGEBENCH_BASE_URL = PLANE;
  await assert.rejects(new SkillsHook({ fetch: s.fetch }).manifest(), ControlUrlRequiredError);
  process.env.FORGEBENCH_CONTROL_URL = CONTROL;
  await new SkillsHook({ fetch: s.fetch }).manifest();
  assert.deepEqual(s.calls, ["GET plane.internal.test/health", "GET control.test/v1/skills/agent-manifest"]);
  assert.deepEqual(s.auth, [null, "Bearer sk_env"]);
});

// A control address without a base address would send model calls to the hosted default.

const HOSTED = "https://api.forgebench.ai";

test("a controlUrl without a baseUrl is refused before any request", () => {
  for (const [argument, env] of [
    [CONTROL, undefined],
    [HOSTED, undefined],
    [undefined, CONTROL],
    [undefined, "http://api.forgebench.ai"],
  ]) {
    delete process.env.FORGEBENCH_CONTROL_URL;
    if (env) process.env.FORGEBENCH_CONTROL_URL = env;
    const s = server();
    assert.throws(
      () => client(s, { controlUrl: argument }),
      (error: unknown) => error instanceof BaseUrlRequiredError && /baseUrl .*FORGEBENCH_BASE_URL/.test(error.message),
    );
    assert.deepEqual(s.calls, []);
  }
});

test("the hosted control address in the environment still works and warns once", async (t) => {
  const warn = t.mock.method(console, "warn", () => undefined);
  const s = server();
  for (const env of ["https://API.forgebench.ai:443/", HOSTED]) {
    process.env.FORGEBENCH_CONTROL_URL = env;
    await client(s).chat.create({ model: "m", messages: MESSAGES });
  }
  assert.deepEqual(s.calls, Array(2).fill("POST api.forgebench.ai/v1/chat/completions"));
  assert.equal(warn.mock.calls.length, 1);
  assert.match(String(warn.mock.calls[0]!.arguments[0]), /FORGEBENCH_BASE_URL/);
});

test("SkillsHook needs no baseUrl", () => {
  process.env.FORGEBENCH_CONTROL_URL = CONTROL;
  new SkillsHook({ apiKey: "sk_test" });
  new SkillsHook({ apiKey: "sk_test", controlUrl: CONTROL });
});
