/** An app with a data plane has two addresses (FB-2193): baseUrl (the plane) and controlUrl. */

import { beforeEach, test } from "node:test";
import assert from "node:assert/strict";

import {
  BaseUrlRequiredError,
  ConflictError,
  ControlUrlRequiredError,
  FeatureNotOnDataPlaneError,
  Forgebench,
  ForgebenchAPIError,
  InternalServerError,
  NotFoundError,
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
function server(reply: (url: URL) => Response | Promise<Response> = () => json({}), health?: () => Response) {
  const calls: string[] = [];
  const auth: (string | null)[] = [];
  const fetchMock: typeof fetch = async (input, init) => {
    const url = new URL(String(input));
    calls.push(`${init?.method ?? "GET"} ${url.host}${url.pathname}`);
    auth.push(new Headers(init?.headers).get("authorization"));
    if (url.pathname === "/health") {
      return health ? health() : json({ status: "ok", own_data_plane: url.host === "plane.internal.test" });
    }
    return reply(url);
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
  // A read asks the address first: a plane that lists the feature would be asked for the run or task itself.
  assert.deepEqual(s.calls.map((c) => c.split("?")[0]), [
    "GET plane.internal.test/health",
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

// Agent tasks on a data plane (FB-2252): sent to a plane only when its /health lists `agent_tasks`.

const TASK = {
  id: "t1", context_id: "c1", status: { state: "working" }, input: { message: { role: "user", parts: [{ text: "go" }] } },
  delivery: "pull", created_at: "2026-12-23T00:00:00Z", updated_at: "2026-12-23T00:00:00Z",
};

const planeHealth = (features: unknown) => () => json({ status: "ok", own_data_plane: true, features });

const tasksServer = (reply: (url: URL) => Response = () => json(TASK)) => server(reply, planeHealth(["agent_tasks"]));

const taskCalls = (forgebench: Forgebench) => [
  () => forgebench.agents.call("billing", { text: "a prompt" }),
  () => forgebench.agents.getTask("billing", "t1"),
  () => forgebench.agents.cancelTask("billing", "t1"),
  () => forgebench.agents.nextTask(),
  () => forgebench.agents.reply("t1", { state: "completed" }),
];

const PLANE_TASK_CALLS = [
  "GET plane.internal.test/health",
  "POST plane.internal.test/v1/agents/billing/tasks",
  "GET plane.internal.test/v1/agents/billing/tasks/t1",
  "POST plane.internal.test/v1/agents/billing/tasks/t1/cancel",
  "GET plane.internal.test/v1/agents/me/tasks/next",
  "POST plane.internal.test/v1/agents/me/tasks/t1/result",
];

for (const [name, options] of [["with controlUrl", { controlUrl: CONTROL }], ["without", {}]] as const) {
  test(`agent tasks go to a plane that lists them (${name})`, async () => {
    const s = tasksServer();
    const forgebench = client(s, { baseUrl: PLANE, ...options });
    for (const call of taskCalls(forgebench)) await call();
    // One keyless question for the whole client, and nothing to the control plane.
    assert.deepEqual(s.calls, PLANE_TASK_CALLS);
    assert.equal(s.auth[0], null);
  });
}

test("a plane that does not list tasks is sent none", async () => {
  for (const features of [undefined, [], ["agent_runs"], "agent_tasks"]) {
    const s = server(() => json(TASK), planeHealth(features));
    const forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL });
    for (const call of [
      () => forgebench.agents.call("billing", { text: "a prompt" }),
      () => forgebench.agents.cancelTask("billing", "t1"),
      () => forgebench.agents.nextTask(),
      () => forgebench.agents.reply("t1", { state: "completed" }),
      () => forgebench.agents.serve(() => "ok", { maxTasks: 1 }),
    ]) {
      await assert.rejects(call(), (e: unknown) =>
        e instanceof FeatureNotOnDataPlaneError && /turned on .* restarted/.test(e.message));
    }
    assert.deepEqual(s.calls, ["GET plane.internal.test/health"]);
  }
});

test("runs stay refused on a plane that lists tasks", async () => {
  const s = tasksServer();
  const forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL });
  // A run made with runs.create can be turned on there; the one-answer run cannot.
  const refused = (hint: boolean) => (e: unknown) =>
    e instanceof FeatureNotOnDataPlaneError && e.message.includes("turned on") === hint;
  await assert.rejects(forgebench.runs.create({ model: "m", input: {} }), refused(true));
  await assert.rejects(async () => forgebench.agents.run("a1", { message: "a prompt" }), refused(false));
  assert.deepEqual(s.calls, ["GET plane.internal.test/health"]);
});

test("features of an address that is no plane change nothing", async () => {
  const s = server(() => json(TASK), () => json({ own_data_plane: false, features: ["agent_tasks"] }));
  const forgebench = client(s, { baseUrl: "https://self-hosted.test", controlUrl: CONTROL });
  await forgebench.agents.call("billing", { text: "hi" });
  await forgebench.agents.getTask("billing", "t1");
  assert.deepEqual(s.calls, [
    "GET self-hosted.test/health",
    "POST self-hosted.test/v1/agents/billing/tasks",
    "GET control.test/v1/agents/billing/tasks/t1",
  ]);
});

for (const [name, baseUrl, host] of [["hosted", undefined, "api.forgebench.ai"], ["http", "http://localhost:8000", "localhost:8000"]] as const) {
  test(`tasks without a plane send what they sent before (${name})`, async () => {
    const s = server(() => json(TASK));
    const forgebench = client(s, { baseUrl });
    for (const call of taskCalls(forgebench)) await call();
    assert.deepEqual(s.calls, PLANE_TASK_CALLS.slice(1).map((c) => c.replace("plane.internal.test", host)));
  });
}

const notOnThePlane = (status: number, body: unknown) => (url: URL) =>
  url.host === "plane.internal.test" ? json(body, status) : json({ ...TASK, status: { state: "completed" } });

const HELD_READ = [
  "GET plane.internal.test/health",
  "GET plane.internal.test/v1/agents/billing/tasks/t1",
  "GET control.test/v1/agents/billing/tasks/t1",
];

for (const [name, status, body] of [
  ["not found", 404, { detail: "task not found" }],
  ["not turned on", 403, { detail: { code: "feature_not_on_data_plane", message: "Not turned on." } }],
] as const) {
  test(`a task the plane does not hold is read from the control plane (${name})`, async () => {
    const s = tasksServer(notOnThePlane(status, body));
    const forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL });
    const task = await forgebench.agents.getTask("billing", "t1", { wait: 5 });
    assert.equal(task.status.state, "completed");
    assert.deepEqual(s.calls, HELD_READ);
  });
}

test("another refused task read is not resent to the control plane", async () => {
  for (const [status, body] of [
    [401, { detail: "no" }],
    [403, { detail: { code: "not_permitted", message: "no" } }],
    [500, { detail: "no" }],
  ] as const) {
    const s = tasksServer(() => json(body, status));
    const forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL });
    await assert.rejects(forgebench.agents.getTask("billing", "t1"), (e: unknown) =>
      e instanceof ForgebenchAPIError && e.status === status);
    assert.deepEqual(s.calls, HELD_READ.slice(0, 2));
  }
});

test("a missing task without controlUrl is not found", async () => {
  const s = tasksServer(() => json({ detail: "task not found" }, 404));
  await assert.rejects(client(s, { baseUrl: PLANE }).agents.getTask("billing", "t1"), NotFoundError);
  assert.deepEqual(s.calls, HELD_READ.slice(0, 2));
});

test("a refused new task or cancel is never resent to the control plane", async () => {
  for (const status of [403, 404]) {
    const s = tasksServer(() => json({ detail: { code: "feature_not_on_data_plane", message: "Not turned on." } }, status));
    const forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL });
    await assert.rejects(forgebench.agents.call("billing", { text: "a prompt" }), ForgebenchAPIError);
    await assert.rejects(forgebench.agents.cancelTask("billing", "t1"), ForgebenchAPIError);
    assert.deepEqual(s.calls, [PLANE_TASK_CALLS[0], PLANE_TASK_CALLS[1], PLANE_TASK_CALLS[3]]);
  }
});

for (const [status, code, type] of [
  [403, "agent_tasks_stopped", PermissionDeniedError],
  [503, "agent_tasks_recovering", InternalServerError],
  [409, "agent_task_storage_full", ConflictError],
  [409, "push_delivery_not_on_data_plane", ConflictError],
] as const) {
  test(`a plane refusal of a new task reaches the caller and is sent once (${code})`, async () => {
    const s = tasksServer(
      () => new Response(JSON.stringify({ detail: { code, message: "no" } }), { status, headers: { "retry-after": "60" } }),
    );
    const forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL, maxRetries: 2 });
    await assert.rejects(forgebench.agents.call("billing", { text: "hi" }), (e: unknown) =>
      e instanceof type && e.code === code);
    assert.deepEqual(s.calls, PLANE_TASK_CALLS.slice(0, 2));
  });
}

test("a worker stops on a refused claim", async () => {
  const s = tasksServer(() => json({ detail: { code: "feature_not_on_data_plane", message: "Not turned on." } }, 403));
  const forgebench = client(s, { baseUrl: PLANE, maxRetries: 2 });
  await assert.rejects(forgebench.agents.serve(() => "ok", { maxTasks: 3 }), (e: unknown) =>
    e instanceof PermissionDeniedError && e.code === "feature_not_on_data_plane");
  assert.deepEqual(s.calls, ["GET plane.internal.test/health", "GET plane.internal.test/v1/agents/me/tasks/next"]);
});

test("a failed check sends tasks to baseUrl, once per call, and asks again", async () => {
  const answers = [() => json({}, 503), () => json({}, 503)];
  const s = server(() => json(TASK), () => (answers.shift() ?? planeHealth(["agent_tasks"]))());
  const forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL });
  await forgebench.agents.call("billing", { text: "hi" });
  await forgebench.agents.getTask("billing", "t1");
  await forgebench.agents.getTask("billing", "t1");
  assert.deepEqual(s.calls, [
    "GET plane.internal.test/health",
    "POST plane.internal.test/v1/agents/billing/tasks",
    "GET plane.internal.test/health",
    "GET plane.internal.test/v1/agents/billing/tasks/t1",
    "GET plane.internal.test/health",
    "GET plane.internal.test/v1/agents/billing/tasks/t1",
  ]);
});

for (const status of [429, 503]) {
  test(`while the check fails a task the plane holds is read there only (${status})`, async () => {
    const s = server(
      (url) => (url.host === "control.test" ? json({ detail: "task not found" }, 404) : json(TASK)),
      () => json({}, status),
    );
    const task = await client(s, { baseUrl: PLANE, controlUrl: CONTROL }).agents.getTask("billing", "t1");
    assert.equal(task.id, "t1");
    assert.deepEqual(s.calls, HELD_READ.slice(0, 2));
  });
}

test("while the check fails a task the plane does not hold is read from the control plane", async () => {
  for (const [status, body] of [
    [404, { detail: "task not found" }],
    [403, { detail: { code: "feature_not_on_data_plane", message: "Not turned on." } }],
  ] as const) {
    const s = server(notOnThePlane(status, body), () => json({}, 503));
    const task = await client(s, { baseUrl: PLANE, controlUrl: CONTROL }).agents.getTask("billing", "t1");
    assert.equal(task.status.state, "completed");
    assert.deepEqual(s.calls, HELD_READ);
  }
});

for (const [name, status, body, type, words] of [
  ["404", 404, { detail: "task not found" }, NotFoundError, /task not found/],
  ["403", 403, { detail: { code: "feature_not_on_data_plane", message: "Not turned on." } }, PermissionDeniedError, /Not turned on/],
] as const) {
  test(`the plane answers when the control plane has no copy (${name})`, async () => {
    for (const how of ["unreachable", 401, 404, 500] as const) {
      const s = tasksServer((url) => {
        if (url.host === "plane.internal.test") return json(body, status);
        if (how === "unreachable") throw new Error("no route");
        return json({ detail: "control's words" }, how);
      });
      const forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL });
      await assert.rejects(forgebench.agents.getTask("billing", "t1"), (e: unknown) =>
        e instanceof type && words.test(e.message));
      assert.deepEqual(s.calls, HELD_READ);
    }
  });
}

test("a task read sent to the control plane is not sent twice", async () => {
  for (const plane of [true, false]) {
    const s = server(() => json({ detail: "task not found" }, 404), () => json({ own_data_plane: plane }));
    await assert.rejects(client(s, { baseUrl: PLANE, controlUrl: CONTROL }).agents.getTask("billing", "t1"), NotFoundError);
    assert.deepEqual(s.calls, [HELD_READ[0], HELD_READ[2]]);
  }
});

test("a check that answers while a read is out does not lose the task", async () => {
  // The first check fails, so the read goes to baseUrl; a second call's check succeeds before the answer is in.
  for (const plane of [true, false]) {
    const answers = [() => json({}, 503)];
    const health = () => (answers.shift() ?? (() => json({ own_data_plane: plane })))();
    const s = server(async (url): Promise<Response> => {
      if (url.host === "control.test") return json(TASK);
      await forgebench.agents.getTask("billing", "t2");
      return json({ detail: { code: "feature_not_on_data_plane", message: "Not turned on." } }, 403);
    }, health);
    const forgebench: Forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL });
    assert.equal((await forgebench.agents.getTask("billing", "t1")).id, "t1");
    assert.deepEqual(s.calls.map((c) => c.split("?")[0]), [
      HELD_READ[0],
      HELD_READ[1],
      HELD_READ[0],
      "GET control.test/v1/agents/billing/tasks/t2",
      HELD_READ[2],
    ]);
  }
});

// Agent runs on a data plane (FB-2267): sent to a plane only when its /health lists `agent_runs`.

const RUN = { id: "r1", status: "succeeded", model: "m" };

const runsServer = (reply: (url: URL) => Response = () => json(RUN)) => server(reply, planeHealth(["agent_runs"]));

const runCalls = (forgebench: Forgebench) => [
  () => forgebench.runs.create({ model: "m", input: { secret: 1 } }),
  () => forgebench.runs.retrieve("r1"),
  () => forgebench.runs.waitForCompletion("r1"),
];

const PLANE_RUN_CALLS = [
  "GET plane.internal.test/health",
  "POST plane.internal.test/v1/runs",
  "GET plane.internal.test/v1/runs/r1",
  "GET plane.internal.test/v1/runs/r1",
];

for (const [name, options] of [["with controlUrl", { controlUrl: CONTROL }], ["without", {}]] as const) {
  test(`agent runs go to a plane that lists them (${name})`, async () => {
    const s = runsServer();
    const forgebench = client(s, { baseUrl: PLANE, ...options });
    for (const call of runCalls(forgebench)) await call();
    // One keyless question for the whole client, and no run to the control plane.
    assert.deepEqual(s.calls, PLANE_RUN_CALLS);
    assert.equal(s.auth[0], null);
  });
}

test("a pinned run and a one-answer run stay refused on a plane that lists runs", async () => {
  const s = runsServer();
  const forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL });
  await assert.rejects(
    forgebench.runs.create({ deployment_id: "d1", deployment_version_id: "v1", input: { secret: 1 } } as never),
    FeatureNotOnDataPlaneError,
  );
  await assert.rejects(async () => forgebench.agents.run("a1", { message: "a prompt" }), FeatureNotOnDataPlaneError);
  await assert.rejects(forgebench.agents.call("billing", { text: "a prompt" }), FeatureNotOnDataPlaneError);
  assert.deepEqual(s.calls, ["GET plane.internal.test/health"]);
});

test("a plane that does not list runs is sent none", async () => {
  for (const features of [undefined, [], ["agent_tasks"], "agent_runs"]) {
    const s = server(() => json(RUN), planeHealth(features));
    const forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL });
    await assert.rejects(forgebench.runs.create({ model: "m", input: { secret: 1 } }), (e: unknown) =>
      e instanceof FeatureNotOnDataPlaneError && /turned on .* restarted/.test(e.message));
    assert.deepEqual(s.calls, ["GET plane.internal.test/health"]);
  }
});

// What a run may already have done when the answer is lost or bad: none of these sends it again.
for (const failure of ["reset", 408, 425, 500, 502, 503, 504] as const) {
  test(`a run is never resent (${failure})`, async () => {
    const s = runsServer(() => {
      if (failure === "reset") throw Object.assign(new TypeError("fetch failed"), { cause: { code: "ECONNRESET" } });
      return new Response(JSON.stringify({ detail: "no" }), { status: failure, headers: { "retry-after": "0" } });
    });
    const forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL, maxRetries: 2 });
    await assert.rejects(forgebench.runs.create({ model: "m", input: { q: 1 } }));
    assert.deepEqual(s.calls, PLANE_RUN_CALLS.slice(0, 2));
  });
}

test("a run that outlives the request timeout is not resent", async () => {
  const s = runsServer();
  const posted: string[] = [];
  const slow: typeof fetch = (input, init) => {
    const url = new URL(String(input));
    if (url.pathname === "/health") return s.fetch(input, init);
    posted.push(`${init?.method} ${url.host}${url.pathname}`);
    return new Promise((_, reject) => init?.signal?.addEventListener("abort", () => reject(new Error("aborted"))));
  };
  const forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL, maxRetries: 2, timeoutMs: 20, fetch: slow });
  await assert.rejects(forgebench.runs.create({ model: "m", input: { q: 1 } }), /timed out/);
  assert.deepEqual(posted, ["POST plane.internal.test/v1/runs"]);
});

const HELD_RUN_READ = [
  "GET plane.internal.test/health",
  "GET plane.internal.test/v1/runs/r1",
  "GET control.test/v1/runs/r1",
];

const runNotOnThePlane = (status: number, body: unknown) => (url: URL) =>
  url.host === "plane.internal.test" ? json(body, status) : json(RUN);

for (const [name, status, body] of [
  ["not found", 404, { detail: "run not found" }],
  ["not turned on", 403, { detail: { code: "feature_not_on_data_plane", message: "Not turned on." } }],
] as const) {
  test(`a run the plane does not hold is read from the control plane (${name})`, async () => {
    const s = runsServer(runNotOnThePlane(status, body));
    const run = await client(s, { baseUrl: PLANE, controlUrl: CONTROL }).runs.retrieve("r1");
    assert.equal(run.status, "succeeded");
    assert.deepEqual(s.calls, HELD_RUN_READ);
  });
}

test("another refused run read is not resent to the control plane", async () => {
  for (const status of [401, 403, 500]) {
    const s = runsServer(() => json({ detail: "not permitted to read this run" }, status));
    const forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL });
    await assert.rejects(forgebench.runs.retrieve("r1"), (e: unknown) =>
      e instanceof ForgebenchAPIError && e.status === status);
    assert.deepEqual(s.calls, HELD_RUN_READ.slice(0, 2));
  }
});

for (const status of [429, 503]) {
  test(`while the check fails a run is read from the address it was sent to (${status})`, async () => {
    const s = server(() => json(RUN), () => json({}, status));
    const forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL });
    await forgebench.runs.create({ model: "m", input: { secret: 1 } });
    await forgebench.runs.retrieve("r1");
    assert.deepEqual(s.calls, [
      "GET plane.internal.test/health",
      "POST plane.internal.test/v1/runs",
      "GET plane.internal.test/health",
      "GET plane.internal.test/v1/runs/r1",
    ]);
  });
}

test("features of an address that is no plane change nothing for runs", async () => {
  const s = server(() => json(RUN), () => json({ own_data_plane: false, features: ["agent_runs"] }));
  const forgebench = client(s, { baseUrl: "https://self-hosted.test", controlUrl: CONTROL });
  await forgebench.runs.create({ model: "m", input: { q: 1 } });
  await forgebench.runs.retrieve("r1");
  assert.deepEqual(s.calls, [
    "GET self-hosted.test/health",
    "POST self-hosted.test/v1/runs",
    "GET control.test/v1/runs/r1",
  ]);
});

for (const [name, baseUrl, host] of [["hosted", undefined, "api.forgebench.ai"], ["http", "http://localhost:8000", "localhost:8000"]] as const) {
  test(`runs without a plane send what they sent before (${name})`, async () => {
    const s = server(() => json(RUN));
    const forgebench = client(s, { baseUrl });
    for (const call of runCalls(forgebench)) await call();
    assert.deepEqual(s.calls, PLANE_RUN_CALLS.slice(1).map((c) => c.replace("plane.internal.test", host)));
  });
}

test("a check that answers while a run read is out does not lose the run", async () => {
  // The first check fails, so the read goes to baseUrl; a second call's check succeeds before the answer is in.
  for (const plane of [true, false]) {
    for (const [status, body] of [
      [404, { detail: "run not found" }],
      [403, { detail: { code: "feature_not_on_data_plane", message: "Not turned on." } }],
    ] as const) {
      const answers = [() => json({}, 503)];
      const health = () => (answers.shift() ?? (() => json({ own_data_plane: plane })))();
      const s = server(async (url): Promise<Response> => {
        if (url.host === "control.test") return json(RUN);
        await forgebench.runs.retrieve("r2");
        return json(body, status);
      }, health);
      const forgebench: Forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL });
      assert.equal((await forgebench.runs.retrieve("r1")).id, "r1");
      assert.deepEqual(s.calls, [
        HELD_RUN_READ[0],
        HELD_RUN_READ[1],
        HELD_RUN_READ[0],
        "GET control.test/v1/runs/r2",
        HELD_RUN_READ[2],
      ]);
    }
  }
});

// A /health that is not answered with 200 and a JSON object says nothing about the address.

for (const [name, status, text] of [
  ["204", 204, null],
  ["301", 301, null],
  ["401", 401, null],
  ["403", 403, null],
  ["404", 404, null],
  ["login page", 200, "<html>Sign in</html>"],
  ["not an object", 200, "[]"],
] as const) {
  test(`a plane whose health is refused is still sent its runs and tasks (${name})`, async () => {
    const s = server(
      (url) => json(url.pathname.includes("/tasks/") ? TASK : RUN),
      () => new Response(text, { status }),
    );
    const forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL });
    await forgebench.runs.create({ model: "m", input: { secret: 1 } });
    await forgebench.runs.retrieve("r1");
    await forgebench.runs.retrieve("r1");
    await forgebench.agents.getTask("billing", "t1");
    // Asked once: not again until the wait is over.
    assert.deepEqual(s.calls, [
      "GET plane.internal.test/health",
      "POST plane.internal.test/v1/runs",
      "GET plane.internal.test/v1/runs/r1",
      "GET plane.internal.test/v1/runs/r1",
      "GET plane.internal.test/v1/agents/billing/tasks/t1",
    ]);
  });
}

test("an address whose health is never found keeps working", async () => {
  const s = server(
    (url) => (url.host === "self-hosted.test" && url.pathname === "/v1/runs/r1" ? json({ detail: "Not Found" }, 404) : json(RUN)),
    () => json({}, 404),
  );
  const forgebench = client(s, { baseUrl: "https://self-hosted.test", controlUrl: CONTROL });
  assert.equal((await forgebench.runs.retrieve("r1")).id, "r1");
  await forgebench.environments.list();
  assert.deepEqual(s.calls, [
    "GET self-hosted.test/health",
    "GET self-hosted.test/v1/runs/r1",
    "GET control.test/v1/runs/r1",
    "GET control.test/v1/environments",
  ]);
  const alone = server(() => json({}), () => json({}, 404));
  const one = client(alone, { baseUrl: "https://self-hosted.test" });
  await one.environments.list();
  await one.environments.list();
  assert.deepEqual(alone.calls, [
    "GET self-hosted.test/health",
    "GET self-hosted.test/v1/environments",
    "GET self-hosted.test/v1/environments",
  ]);
});

for (const [name, refused] of [
  ["404", () => json({}, 404)],
  ["login page", () => new Response("<html>Sign in</html>", { status: 200 })],
] as const) {
  test(`a refused health is asked again after the wait (${name})`, async (t) => {
    const answers = [refused];
    const s = server(() => json(RUN), () => (answers.shift() ?? planeHealth(["agent_runs"]))());
    const forgebench = client(s, { baseUrl: PLANE, controlUrl: CONTROL });
    await forgebench.runs.retrieve("r1");
    await forgebench.runs.retrieve("r1");
    const later = Date.now() + 61_000;
    t.mock.method(Date, "now", () => later);
    await forgebench.runs.retrieve("r1");
    assert.deepEqual(s.calls, [
      "GET plane.internal.test/health",
      "GET plane.internal.test/v1/runs/r1",
      "GET plane.internal.test/v1/runs/r1",
      "GET plane.internal.test/health",
      "GET plane.internal.test/v1/runs/r1",
    ]);
  });
}
