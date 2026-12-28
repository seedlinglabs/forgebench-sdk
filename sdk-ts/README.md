# @seedlinglabs/forgebench-sdk

Official **TypeScript SDK** for the [Forgebench](../../README.md) enterprise AI control plane.

Typed, runtime-agnostic client over the governed chokepoint. Every chat call your
code makes flows through the server's single tenant transaction — **budget pre-gate
→ per-tenant provider key injection → gateway call → one metering event + one
hash-chained audit row**. The SDK never sends provider credentials (`api_key` /
`api_base`); they are injected server-side from the vault and stripped from any
client-supplied request.

- **Model-agnostic.** Defaults to the offline `mock-gpt` model (no keys required).
- **Tenant isolation is server-side.** You authenticate with one credential; the
  control plane resolves it to a tenant-scoped Principal enforced by Postgres RLS.
  The SDK never handles tenant ids.
- **No runtime dependencies.** Built on the platform `fetch`. Runs on Node ≥18,
  Deno, browsers, and edge runtimes.

## Install

Not published to npm. Every release on the public SDK repo carries a
prebuilt package, which installs with npm, pnpm or yarn (always the latest
stable release):

```bash
npm install https://github.com/seedlinglabs/forgebench-sdk/releases/latest/download/forgebench-sdk-ts.tgz
```

To pin an exact version, use
`releases/download/ts-vX.Y.Z/forgebench-sdk-ts.tgz` instead (previews end in
`-preview`) — see [Releases](https://github.com/seedlinglabs/forgebench-sdk/releases).
Installing from git (`github:…#path:/sdk-ts`) does not work: npm cannot
install a subfolder of a repository, and pnpm 10+ refuses to build a git
dependency.

## Workflows

A workflow is a named group of agents (steps) an app runs in order. Register it once, then drive it with
one key per step:

```ts
const me = await forgebench.whoami();
const created = await forgebench.workflows.register({
  name: "Question paper",
  owner_identity_id: me.identity_id,
  steps: [{ name: "grading", model: "mock-gpt" }, { name: "retry", model: "mock-gpt" }],
  edges: [{ from: "grading", to: "retry", kind: "sequence" }],
});
const keys = Object.fromEntries(created.credentials.map((c) => [c.step, c.credential!.api_key])); // shown once; `credential` is null for a step that attaches an existing agent ({ agent_id })

const run = forgebench.workflow("question-paper", keys).run();
await run.step("grading").chat({ model: "mock-gpt", messages });  // uses grading's key
await run.step("retry").chat({ model: "mock-gpt", messages });    // parentCallId = grading's call_id
console.log(run.rootCallId);

await forgebench.workflows.checks("question-paper");              // wired? threaded? seeing traffic?
```

Each step call uses that step's key and names the previous call of the run as its parent (`X-Parent-Call`);
the first call is a root. A streamed step call (`step.stream`) becomes the next call's parent once its
`callId` is known, so iterate it to the end first. Also `workflows.list/get/update/archive/addStep/removeStep/addEdge/removeEdge`,
`workflows.suggestions()` (groups of existing agents that look like a workflow, from scanned code and observed calls),
`workflows.acceptSuggestion(fingerprint, { name, edges })` (existing agents become steps; no key is created), `workflows.dismissSuggestion(fingerprint)`
and `forgebench.agents.register(...)` (`issue_credential: false` registers sealed).

## Authentication

Use **either**:

- `apiKey` — an `sk_...` secret (programmatic / server-side). Created via
  `forgebench.keys.create(...)`, or from the [forgebench.ai](https://forgebench.ai)
  console (Settings → API Keys).
- `token` — a control-plane **session JWT** minted by the OIDC login callback
  (human / console use).

Both map to `Authorization: Bearer <credential>` and resolve to the same Principal.

```ts
import { Forgebench } from "@seedlinglabs/forgebench-sdk";

// apiKey defaults to $FORGEBENCH_API_KEY and baseUrl to $FORGEBENCH_BASE_URL (then https://api.forgebench.ai);
// pass "http://localhost:8000" for local dev.
const forgebench = new Forgebench();
```

Since 1.5.0 the client reads `FORGEBENCH_API_KEY`, `FORGEBENCH_BASE_URL` and `FORGEBENCH_CONTROL_URL` from
`process.env`, as the Python and Java SDKs do; an option you pass wins, and a `token` is never replaced by the
environment key. Before 1.5.0 they were ignored, so check that an app with `FORGEBENCH_BASE_URL` set means it.

## Workspaces with a data plane (1.5.0)

If your workspace runs its own data plane, the app has two addresses:

```ts
new Forgebench({
  baseUrl: "https://forgebench.internal.example.com", // your data plane, or $FORGEBENCH_BASE_URL
  controlUrl: "https://api.forgebench.ai",            // the control plane, or $FORGEBENCH_CONTROL_URL
});
```

`SkillsHook` takes the same two.

- **To `baseUrl`:** chat, audio, agent tools, tracing, `whoami` and `health`. Your prompts and traces go there.
- **To `controlUrl`:** `agents.*` (apart from runs and tasks below), `keys`, `deployments`, `audit`,
  `metering`, `workflows`, `environments`, `skills` and `SkillsHook`, and `voice` administration.
  Also reading a run or task it already holds: `runs.retrieve`, `runs.waitForCompletion`
  and `agents.getTask`.
- **Not available on your own deployment yet:** `agents.run`, and a pinned run (`runs.create` with
  `deployment_version_id`), throw `FeatureNotOnDataPlaneError`.
- **Agent runs** (`runs.create`/`retrieve`/`waitForCompletion`) go to `baseUrl` when your data plane's `/health`
  lists `agent_runs`. Only agents bound to AgentCore run there. When it does not list them, reads come from
  `controlUrl` and `runs.create` throws `FeatureNotOnDataPlaneError`, sending nothing. A run made before your
  workspace moved is not on your plane, so `runs.retrieve` then reads it from `controlUrl`; only the run id goes
  there. The client keeps the list for its life: restart running apps after agent runs are turned on. A run is never
  resent for you after a timeout, a dropped connection or a `5xx`, because the agent may have acted already.
- **Agent tasks** (`agents.call`/`getTask`/`cancelTask`/`nextTask`/`reply`/`serve`) go to `baseUrl` when your data
  plane's `/health` lists `agent_tasks`. When it does not, `agents.getTask` reads from `controlUrl` and the others
  throw `FeatureNotOnDataPlaneError`, sending nothing. A task opened before your workspace moved is not on your
  plane, so `agents.getTask` then reads it from `controlUrl`. The client keeps the list for its life: restart
  running apps after agent tasks are turned on.
  That read of an old task sends the callee's name and the task id, never content, to `controlUrl`; an app that needs
  no old tasks, and no other control-plane method, can leave `controlUrl` out.
  If `controlUrl` cannot be reached, or answers an error such as 401 or 5xx, that read ends with your plane's own
  "not found" or refusal.
  And while your plane cannot be reached, reading an older run or task fails too, although the control plane holds it.

Your plane can refuse a run: `PermissionDeniedError` (`code` `feature_not_on_data_plane`: not turned on for this
workspace; `agent_runs_stopped`: no new runs; `agent_invoke_refused`: this key may not run this agent), `ConflictError`
(`agent_not_on_runtime`, `runtime_halted`, `runtime_not_allowed`, `agent_run_storage_full`), `ForgebenchAPIError` (413,
`agent_run_input_too_large`) or `InternalServerError` (503: `agent_runtime_busy`, send it again shortly;
`agent_runtime_unavailable`, ask your administrator).

Your plane can refuse a task: `PermissionDeniedError` (`code` `feature_not_on_data_plane`: not turned on for this
workspace; `agent_tasks_stopped`: no new tasks), `InternalServerError` (`agent_tasks_recovering`: send it again in a
minute, it is not resent for you) or `ConflictError` (`agent_task_storage_full`, `push_delivery_not_on_data_plane`).
`serve` throws a refused claim and stops.

A control address needs a base address too: `controlUrl` without `baseUrl` is refused, and only
`FORGEBENCH_CONTROL_URL=https://api.forgebench.ai` alone keeps working, with a warning. `FORGEBENCH_CONTROL_URL` wins
even when the `baseUrl` you pass is not a data plane, so unset it for local use.

The key is sent only to these two addresses. Without `controlUrl`, a control-plane method throws
`ControlUrlRequiredError` and is not sent. To tell, the SDK asks an `https` `baseUrl` other than `api.forgebench.ai`
for its `/health`, without the key, before the first such, task or run method, and keeps the answer for the life of
the client. A check that gets no answer, a `429` or a `5xx` is repeated on the next call; one that is refused or
unreadable (a login page, say) is repeated after 60 seconds. A proxy in front of your data plane must let `/health`
through. If you have no data plane, you don't need `controlUrl`.

A control plane that refuses a call for a workspace with a data plane throws `WorkspaceOnDataPlaneError` (403, a
`PermissionDeniedError`); `dataPlaneOrigin` names the address to use as `baseUrl`. The SDK does not resend the
call there.

## Chat (the governed chokepoint)

```ts
const res = await forgebench.chat.create({
  model: "mock-gpt", // omit to use the server default
  messages: [{ role: "user", content: "Hello, Forgebench." }],
});

console.log(res.choices[0]?.message.content);
console.log("tokens:", res.usage.total_tokens);
```

### Streaming

```ts
for await (const chunk of forgebench.chat.stream({
  messages: [{ role: "user", content: "Stream me a reply." }],
})) {
  process.stdout.write(chunk.choices[0]?.delta.content ?? "");
}

// …or accumulate to a single string:
const text = await forgebench.chat.streamToText(
  { messages: [{ role: "user", content: "hi" }] },
  { onToken: (t) => process.stdout.write(t) },
);
```

The SDK parses the SSE stream and consumes the terminal `[DONE]` sentinel for you.
`timeoutMs` bounds each request attempt until response headers arrive. For a
deadline that also applies while consuming SSE, pass a caller signal such as
`{ signal: AbortSignal.timeout(90_000) }` to `chat.stream` or streaming
`agents.run`. Aborting cancels the response body and rejects the next stream
read with `ForgebenchConnectionError`. An opened stream is never retried.

`chat.stream()` also carries `traceId` / `callId` (set once the response starts):

```ts
const stream = forgebench.chat.stream({ messages });
for await (const chunk of stream) process.stdout.write(chunk.choices[0]?.delta.content ?? "");
console.log(stream.traceId, stream.callId);
```

### Tracing your agent

Mark the steps you want to see and every run becomes one nested trace — the
agent, its functions and tools, and each model call (with tokens and cost)
under the step that made it. Steps are sent in the background with the same
API key; no other keys or setup. The SDK only writes traces — read them in the
console.

```ts
import { Forgebench, observe, updateActiveTrace } from "@seedlinglabs/forgebench-sdk";

const forgebench = new Forgebench({ apiKey: process.env.FORGEBENCH_API_KEY! });

const getWeather = observe(async (city: string) => ({ city, temp: 18 }), { name: "get_weather", asType: "tool" });

const run = observe(async (question: string) => {
  updateActiveTrace({ userId: "customer-42", sessionId: "chat-7", tags: ["support"] });
  await forgebench.startActiveObservation("plan", (plan) => plan.update({ output: { steps: 2 } }), { asType: "chain" });
  const weather = await getWeather("sf");
  const reply = await forgebench.chat.create({ messages: [{ role: "user", content: question }] }); // nested
  return reply.choices[0]?.message.content;
}, { name: "support-agent", asType: "agent" });

await run("what is the weather in sf?");
await forgebench.flush(); // only in short scripts / serverless; long-running apps send in the background
```

| API | What it does |
|---|---|
| `observe(fn, { name, asType, captureInput, captureOutput })` | Wraps a function (sync or async): arguments, result, duration. An error is recorded and re-thrown. |
| `startActiveObservation(name, fn, { asType, input, metadata })` | Runs `fn(observation)` as the active step; returns what `fn` returns. |
| `startObservation(name, opts)` / `observation.end()` | A step that is not active, for work that starts and ends in different places. |
| `observation.update({ output, metadata, level, statusMessage })` | Change a step before it ends. |
| `updateActiveObservation({...})` / `updateActiveTrace({ userId, sessionId, tags, metadata, name })` | Update the active step / the trace. |
| `getActiveTraceId()` / `getActiveObservationId()` / `await createTraceId(seed?)` | Ids for logs and linking. |
| `forgebench.flush()` / `forgebench.shutdown()` | Send now / send and stop. |

`createTraceId(seed)` requires `globalThis.crypto.subtle`. On Node 18, enable it
when starting the application with `node --experimental-global-webcrypto app.mjs`.
Calls to `createTraceId()` without a seed work with the default Node 18 flags.

The module-level functions record with the most recently created client;
`forgebench.observe(...)` etc. pin one. `asType` is one of `span`, `agent`,
`tool`, `chain`, `retriever`, `embedding`, `evaluator`, `guardrail`, `event`;
names are yours to choose. Configure with `new Forgebench({ tracing: { enabled,
sampleRate, environment, release, mask, flushAt, flushIntervalMs, maxQueueSize } })`
or the `FORGEBENCH_TRACING_ENABLED`, `FORGEBENCH_SAMPLE_RATE`,
`FORGEBENCH_ENVIRONMENT` and `FORGEBENCH_RELEASE` environment variables.
Concurrent async steps keep their own parents on Node ≥20.16 / 22 and Bun
(`AsyncLocalStorage`); other runtimes nest sequential code correctly. Tracing
never fails your agent: a failed send is logged and dropped. Create one client
and reuse it.

### Trace attribution

Inside a traced step these are filled in for you. Outside one, set them per call:

```ts
const res = await forgebench.chat.create({
  messages,
  trace_id: newTraceId(),     // group the calls of one turn (1-64 chars)
  user: "customer-42",        // the trace's user (your end user)
  session_id: "checkout-7",   // groups traces into a session
  tags: ["checkout"],         // extra trace tags
  dimensions: { region: "eu" },
});
```

None of these reach the model provider. The server also honours a W3C
`traceparent` header when no `trace_id` is sent.

### Call lineage (who called what)

Every governed response carries a `call_id` — this call's row on the control
plane's ledger. Pass it as `parentCallId` on the calls it *causes* and the
ledger records them as children: cost rolls up to the root, and the console
draws the run as a tree instead of a flat set of rows sharing a trace.
`trace_id` groups; `parentCallId` structures.

```ts
const plan = await forgebench.chat.create({ messages: [...] });

// A follow-up turn caused by `plan` (a sub-agent's turn, the next step of a
// tool loop) — recorded as its child, inheriting its root.
const step = await forgebench.chat.create(
  { messages: [...] },
  { parentCallId: plan.call_id },
);
```

The header is correlation only — it never affects whether a call is allowed or
what it costs, and an unknown or malformed value simply starts a new root. On
the streaming path the id rides the `X-Call-Id` response header instead.

### Tools, through the door

```ts
const tools = await forgebench.agentTools.openaiSchema();
const turn = await forgebench.chat.create({ model: "mock-gpt", messages, tools });
messages.push(
  ...(await forgebench.agentTools.dispatch(
    turn.choices[0].message.tool_calls,
    (name, args) => myMcp.call(name, args),
    { callId: turn.call_id! },
  )),
);
```

### Agent → agent (A2A tasks)

```ts
const task = await forgebench.agents.call("qp-research", {
  text: "10 MCQs on photosynthesis",
  data: { grade: 9 },
  parentCallId: plan.call_id,
});
const notes = artifactText(task);

// Be a callee with no inbound port (pull delivery):
await forgebench.agents.serve(async (task, reply) => {
  const turn = await forgebench.chat.create(
    { model: "mock-gpt", messages: [{ role: "user", content: messageText(task.input.message) }] },
    { parentCallId: task.call_id },
  );
  return reply.done({ text: turn.choices[0].message.content ?? "" });
});
```

### Governed skills on your own servers

An agent hosted by Forgebench gets its skills composed for it. An agent that runs
in your own process gets them through `SkillsHook`, using the **agent's own key**:

```ts
import { Forgebench, SkillsHook } from "@seedlinglabs/forgebench-sdk";

const hook = new SkillsHook({ apiKey: process.env.AGENT_KEY! });   // reads only this agent's skills
const client = hook.wrap(new Forgebench({ apiKey: process.env.AGENT_KEY! }));  // or new OpenAI({...})
await client.chat.create({ messages: [{ role: "user", content: "..." }] });
```

`wrap` patches `chat.create` here and `chat.completions.create` on the OpenAI
client. Each call adds the agent's optional skills before your system prompt and
the workspace's mandatory skills after it under `# MANDATORY POLICY`, and sends
`X-Forgebench-Skills` so the call is attributed to those exact versions. The
manifest is cached and re-checked with an `ETag` every `refreshMs` (60 s by
default). If Forgebench is unreachable the cached copy keeps working; with nothing
cached the hook throws `SkillsUnavailableError` rather than call the model without
its policy. Without `wrap`, use `await hook.apply(messages)` and `await hook.headers()`.

To pick up a change at once, register a webhook (`POST /v1/skills/webhooks`, admin)
and pass each delivery, with its raw body, to the hook:

```ts
app.post("/forgebench-skills", express.raw({ type: "*/*" }), async (req, res) => {
  try {
    await hook.handleWebhook(req.body, req.get("X-Forgebench-Signature"), WEBHOOK_SECRET);
    res.sendStatus(200);
  } catch {
    res.sendStatus(401);   // WebhookVerificationError
  }
});
```

`await hook.writeFiles("./skills")` writes each skill as `<name>/SKILL.md` for
runtimes that load skills from disk (Node only; everything else needs just
`fetch` and Web Crypto).

The gateway does not rely on the hook. With the agent's
`config.skill_hooks.enforcement` set to `inject`, a call missing a mandatory skill
gets it added; with `block`, it is refused with 403 `mandatory_skills_missing`.

### Who the end user of a chat is

For agents that answer chats on your own deployment. Your backend says who is chatting
and signs it; your tool server checks it before it reads anybody's data. The model never
sees it. Both run on a server, never in a browser.

```ts
import { ChatSigner } from "@seedlinglabs/forgebench-sdk";

// The key: `forgebench agent key new backend.pem`. Its public half goes into your agents file, under `backends`.
const signer = new ChatSigner({
  privateKey: await readFile("backend.pem", "utf8"), address: "https://agents.example.com",
  workspace: WORKSPACE_ID, environment: "prod", agent: AGENT_ID,
});
const statement = await signer.open({ endUser: "user-812", subject: { customer: "4711" }, level: "verified" });
// → "statement" of POST /v1/agents/{agent}/sessions. For one use within 60 seconds: sign a new one for each try.
```

A deployment that answers 422 for `statement` does not take signed openings yet.

`level` has no default. Say `"verified"` only if the person has signed in with you; a phone
number alone is `"claimed"`. Every tool that needs the end user gets all of `subject`. Send ids as
text: a whole number above 2^53 - 1 is refused, because not every language reads it exactly.

```ts
import { SubjectCheck, fetchSubjectKeys } from "@seedlinglabs/forgebench-sdk";

const check = new SubjectCheck({ // one per tool server; keep it
  issuer: "https://agents.example.com", audience: "https://orders.example.com/mcp",
  workspace: WORKSPACE_ID, environment: "prod", accept: "verified",
  keys: () => fetchSubjectKeys("https://agents.example.com"),
});

const who = await check.check(params._meta, "list_orders"); // rejects with SubjectRefused: do not answer
const orders = await ordersOf(who.subject.customer);        // never from the arguments
```

It refuses a statement for another server, tool or workspace, one that is older than 60
seconds, and one that was used before. With several processes, give `firstUse` a shared
memory. `forgebench tool test` checks your server.

### Voice (1.3.0)

```ts
import { Forgebench, voiceHeaders, ForgebenchStreamError } from "@seedlinglabs/forgebench-sdk";

const fb = new Forgebench();
// Speech to text / text to speech (governed; `session` groups the Voice Conversation)
const t = await fb.audio.transcriptions.create({ file: { data, filename: "clip.wav" }, model: "gpt-4o-transcribe", session: "conv-1" });
const s = await fb.audio.speech.create({ model: "tts-1", input: "Hello", voice: "alloy", session: "conv-1" }); // s.traceId

// Tie your own pipeline's calls to one conversation (X-Forgebench-Session / -Turn / traceparent)
const headers = voiceHeaders("conv-1", { turn: 2 });

// Streaming agent run: events in server order
try {
  for await (const event of fb.agents.run(agentId, { message: "hi", stream: true, session: "conv-1" })) { /* ... */ }
} catch (e) {
  if (e instanceof ForgebenchStreamError) { /* e.code, e.message */ }
}

// Voice admin (writes need admin; `update(await get())` round-trips)
const policy = await fb.voice.policy.get();
await fb.voice.policy.update({ ...policy, voice_trace_content: false });
await fb.voice.assets.update(assetId, { expires_at: null }); // null clears a field
```

- **Errors:** pre-stream failures throw the usual typed errors (402
  `BudgetExceededError`, 403, 422 `UnprocessableEntityError` for refusals such as
  `disclosure_missing`). Once a stream is open, an SSE `event: error` frame, or a
  stream that ends without `agent.run.completed` / `[DONE]`, throws
  `ForgebenchStreamError` (`code: "stream_truncated"` for the latter).
- **Trace headers:** `TRACE_ID_HEADER` (`X-Trace-Id`) is the chat response header;
  `AUDIO_TRACE_ID_HEADER` (`X-Forgebench-Trace-Id`) is the `/v1/audio/*` one.
- **`voice_trace_content`** (policy, default off) gates whether gateway
  transcripts/TTS text AND your telemetry content are recorded on traces.

## Environments

Stages (dev, staging, prod) agents are placed in and promoted through. Reads work on any plan; writes need an
admin on a Team or Enterprise plan (402 `plan_required`).

```ts
await fb.environments.create({ name: "Dev" });
await fb.environments.create({ name: "Production", is_production: true });
await fb.environments.list(); // { environments, entitlement: { allowed, required_plan } }

await fb.agents.addToEnvironment(agentId, { environment: "dev" });   // no environment yet: placed, same key
const added = await fb.agents.addToEnvironment(agentId, { environment: "prod" }); // new instance; added.credential.api_key once
await fb.agents.environments(agentId);                               // the agent in every environment, with drift
await fb.agents.promote(agentId, { to: "prod", dry_run: true });     // per-field outcomes; keys and budgets never carry
await fb.agents.list({ environment: "prod" });

await fb.workflows.placeEnvironment("qp", "dev");
await fb.workflows.promote("qp", { from: "dev", to: "prod", dry_run: true });
```

`workflows.register`, `workflows.get`, `workflows.checks` and `agents.register` take `environment` too.

## Budget enforcement (HTTP 402)

The chokepoint rejects over-budget tenants **before** any provider call, so no
spend occurs on a rejected request. The SDK surfaces this as a typed error:

```ts
import { BudgetExceededError } from "@seedlinglabs/forgebench-sdk";

try {
  await forgebench.chat.create({ messages: [{ role: "user", content: "again" }] });
} catch (err) {
  if (err instanceof BudgetExceededError) {
    console.error("Tenant is over budget:", err.code, err.requestId);
  } else {
    throw err;
  }
}
```

The seeded demo tenant has a `monthly_limit_usd` of `0.01`, so a short loop of
`mock-gpt` calls trips a 402 — exactly what `scripts/demo.sh` demonstrates.

### Token caps

Tenants, models, agents and API keys can also carry **token caps** (monthly and
daily; set in the console, or via `monthly_token_limit` / `daily_token_limit` on
`agents.register`, workflow steps and `keys.create`). A call that would exceed one
is rejected with the same 402 *before* the provider is called, as a
`TokenCapExceededError` — a subclass of `BudgetExceededError`, so the handler above
still catches it. Check `instanceof TokenCapExceededError` to tell the two apart:

```ts
import { TokenCapExceededError } from "@seedlinglabs/forgebench-sdk";

try {
  await forgebench.chat.create({ messages: [{ role: "user", content: "again" }] });
} catch (err) {
  if (err instanceof TokenCapExceededError) {
    // level: "tenant" | "model" | "agent" | "key"; period: "monthly" | "daily"
    console.error(err.level, err.period, err.usedTokens, "/", err.limitTokens);
  }
}
```

## Agents, runs, deployments

```ts
const agent = await forgebench.agents.create({
  name: "support-bot",
  model: "mock-gpt",
  system_prompt: "You are concise.",
});

const run = await forgebench.runs.create({ agent_id: agent.id, input: { topic: "refunds" } });
const finished = await forgebench.runs.waitForCompletion(run.id, { intervalMs: 1000 });
console.log(finished.status, finished.output);

const deployment = await forgebench.deployments.create({ agent_id: agent.id, name: "prod" });
```

`waitForCompletion` has no total polling deadline unless `timeoutMs` is supplied. A timeout or `AbortSignal` stops waiting without cancelling the run; retrieve the retained run ID or wait again. Individual HTTP requests retain the configured transport timeout and bounded retries. Polling deadlines are checked between those requests.


## Governance: audit + metering

```ts
const summary = await forgebench.metering.summary();
console.log(`spent $${summary.spent_usd} of $${summary.monthly_limit_usd}`);

const entries = await forgebench.audit.list({ limit: 20 });
// entries[i].prev_hash / row_hash form a per-tenant tamper-evident hash chain.
```

## Identity

```ts
const me = await forgebench.whoami(); // GET /v1/auth/whoami
console.log(me.tenant_id, me.roles, me.auth_method);

await forgebench.health(); // unauthenticated liveness
```

## API keys

```ts
const created = await forgebench.keys.create({ name: "ci", scopes: ["chat:write"] });
console.log(created.api_key); // ⚠️ shown ONCE — store it now

const keys = await forgebench.keys.list();      // safe view, no secrets
await forgebench.keys.revoke(created.id);
```

## Error handling

All non-2xx responses map to a specific subclass of `ForgebenchAPIError`
(`status`, `code`, `body`, `requestId`):

| HTTP | Error |
| ---- | ----- |
| 400  | `BadRequestError` |
| 401  | `AuthenticationError` |
| 402  | `BudgetExceededError` (`TokenCapExceededError` when `code` is `token_cap_exceeded`) |
| 403  | `PermissionDeniedError` (RBAC; `WorkspaceOnDataPlaneError` when `code` is `workspace_on_data_plane`) |
| 404  | `NotFoundError` |
| 409  | `ConflictError` |
| 422  | `UnprocessableEntityError` |
| 429  | `RateLimitError` |
| 5xx  | `InternalServerError` |

Network and caller abort failures raise `ForgebenchConnectionError`. Timeouts waiting for response headers raise
`ForgebenchTimeoutError`. Reads retry transient failures (408/425/429/5xx, read timeouts, network errors; shared contract: `packages/sdk-contract/RETRY.md`) with
exponential backoff + jitter (`maxRetries`, default 2). Other writes (`POST`/`PATCH`)
retry only on 429 or a failed connect — never on a 5xx or a dropped connection,
since the call may already have run.

Chat calls are the exception: each `chat.create` / `chat.stream` sends one
`Idempotency-Key` (a uuid4, or yours from `headers`) on every retry, so it retries
like a read and is never billed twice. A retry of a call that already completed
gets the stored response back (`Idempotent-Replayed: true`) or a `ConflictError`
(409). A 409 `idempotency_key_in_flight` (the first call is still running) is retried
after its `Retry-After`; `idempotency_key_completed` / `_reused` never are. The error
carries the key as `idempotencyKey`. A key in `defaultHeaders` is ignored with a warning.
A stream retries only before it opens; once events are flowing nothing is retried.

> **Behaviour change in 1.1.0:** `POST`/`PATCH` are no longer retried on 5xx or connection loss
> (they were in 1.0.x); only 429 and failed-to-connect are retried.

## Client options

```ts
new Forgebench({
  baseUrl: "https://api.forgebench.ai",  // default; omit for prod, or pass "http://localhost:8000" for local dev
  controlUrl: undefined,   // only for a workspace with a data plane (see above)
  apiKey: "sk_...",        // or `token: "<control-plane JWT>"`
  timeoutMs: 60_000,       // response-header timeout per attempt
  maxRetries: 2,           // transient-failure retries
  defaultHeaders: {},      // merged into every request
  fetch: customFetch,      // override for tests / non-global-fetch runtimes
});
```

## Build

```bash
npm install
npm run build      # emits dist/ (ESM + .d.ts)
npm run typecheck  # strict type-check, no emit
```

## License

Apache-2.0. Pairs with the [Python SDK](../sdk-py).
