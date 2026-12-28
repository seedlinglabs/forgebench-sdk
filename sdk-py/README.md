# Forgebench Python SDK

Official Python client for the **Forgebench** control plane. A thin,
dependency-light wrapper (only [`httpx`](https://www.python-httpx.org/)) over the
api-key (`sk_...`) surface — Forgebench's permanent programmatic path.

Model calls use the **governed chokepoint**: the request is authenticated,
tenant-isolated via Postgres Row-Level Security, **budget-gated before any
provider call** (an over-budget request returns HTTP `402` *before* tokens are
spent), then metered and written to a per-tenant hash-chained audit log. The SDK
surfaces that 402 as a typed `BudgetExceededError`.

The chat surface is OpenAI-shaped, so existing tooling maps cleanly — but the
default model is `mock-gpt`, which needs **no external API key**, so the whole
thing runs offline against a local stack.

Choose an available production model per call or once on the client:

```python
client = Forgebench(default_model="vertex-gemini-2.5-pro")  # when enabled for your key
client.chat.completions.create(messages=[{"role": "user", "content": "Hello"}])
```

This sends one completion request using the configured model, without a mock
probe or model discovery. `AsyncForgebench` supports the same option. A per-call
`model` overrides it, including an explicit `mock-gpt`. Without configuration,
the legacy `mock-gpt` default remains; a workspace excluding mock rejects that
request with `403` before provider dispatch. The SDK does not infer a preferred
provider or change spend by automatically picking another model. Existing
agent-bound keys still use their approved model on the server. `auto/*` remains
opt-in and must be permitted by the key's model allowlist.

## Install

Not published to PyPI — install from the public SDK repo (always the latest
stable release):

```bash
pip install "git+https://github.com/seedlinglabs/forgebench-sdk.git#subdirectory=sdk-py"
```

Pin an exact version instead with `@py-vX.Y.Z` — see
[Releases](https://github.com/seedlinglabs/forgebench-sdk/releases).

Requires Python 3.9+.

## Get an API key

Sign up at [forgebench.ai](https://forgebench.ai) and create an `sk_...` key
from the console (Settings → API Keys) — shown once at creation time.

## Quick start

```python
from forgebench import Forgebench, BudgetExceededError

# api_key defaults to $FORGEBENCH_API_KEY; base_url to $FORGEBENCH_BASE_URL
# (falling back to the production control plane, https://api.forgebench.ai).
# Pass base_url="http://localhost:8000" to run against a local stack instead.
client = Forgebench(api_key="sk_...")

# Who am I? (verifies auth + tenant)
me = client.whoami()
print(me.tenant_id, me.roles)

# Chat completion through the governed chokepoint.
resp = client.chat.completions.create(
    model="mock-gpt",
    messages=[{"role": "user", "content": "Prove the governed path works."}],
)
print(resp.choices[0].message.content)
print(resp.usage.total_tokens)
```

### Streaming

```python
stream = client.chat.completions.create(
    model="mock-gpt",
    messages=[{"role": "user", "content": "Stream me a sentence."}],
    stream=True,
)
for chunk in stream:
    delta = chunk.choices[0].delta.content if chunk.choices else None
    if delta:
        print(delta, end="", flush=True)
print(stream.trace_id, stream.call_id)  # set once the response starts
```

### Tracing your agent

Mark the steps you want to see and every run becomes one nested trace — the
agent, its functions and tools, and each model call (with tokens and cost)
under the step that made it. These SDK observations are sent in the background with the runtime
API key. The separate content-free OTel exporter below requires a telemetry key. The SDK only writes traces — read them in the
console.

```python
from forgebench import Forgebench, observe

fb = Forgebench()

@observe(as_type="tool")
def get_weather(city: str) -> dict:
    return {"city": city, "temp": 18}

@observe(as_type="agent", name="support-agent")
def run(question: str) -> str:
    fb.update_current_trace(user_id="customer-42", session_id="chat-7", tags=["support"])
    with fb.start_as_current_observation("plan", as_type="chain") as plan:
        plan.update(output={"steps": 2})
    weather = get_weather("sf")
    reply = fb.chat.completions.create(model="mock-gpt", messages=[...])  # nests under "support-agent"
    return reply.choices[0].message.content

run("what is the weather in sf?")
fb.flush()  # only in short scripts; long-running apps send in the background
```

```
support-agent  (agent)
├── plan  (chain)
├── get_weather  (tool)      input {"city": "sf"}  output {"city": "sf", "temp": 18}
└── mock-gpt  (generation)   tokens, cost
```

| API | What it does |
|---|---|
| `@observe(name=None, as_type="span", capture_input=True, capture_output=True)` | Records each call of a function (sync or async): arguments, return value, duration. An exception is recorded as an error and re-raised. |
| `fb.start_as_current_observation(name, as_type=..., input=..., metadata=...)` | Context manager for a block of code; returns the `Observation`. |
| `fb.start_observation(...)` / `observation.end()` | A step that is not current, for work that starts and ends in different places. |
| `observation.update(output=..., metadata=..., level=..., status_message=...)` | Change a step before it ends. |
| `fb.update_current_observation(...)` / `fb.update_current_trace(user_id=, session_id=, tags=, metadata=, name=)` | Update the current step / the trace. |
| `fb.get_current_trace_id()` / `fb.get_current_observation_id()` / `fb.create_trace_id(seed=None)` | Ids for logs and linking. |
| `bind_context(fn)` | Keeps the current step when `fn` runs in a thread pool (`asyncio` needs nothing). |
| `fb.flush()` / `fb.close()` | Send now / send and stop. |

`as_type` is one of `span`, `agent`, `tool`, `chain`, `retriever`,
`embedding`, `evaluator`, `guardrail`, `event`; names are yours to choose.
Configure with `Forgebench(tracing=TracingConfig(...))` — `enabled`,
`sample_rate`, `environment`, `release`, `mask` (runs on every input/output
before it leaves), `flush_at`, `flush_interval`, `max_queue_size` — or the
`FORGEBENCH_TRACING_ENABLED`, `FORGEBENCH_SAMPLE_RATE`,
`FORGEBENCH_ENVIRONMENT` and `FORGEBENCH_RELEASE` environment variables.
Tracing never fails your agent: a failed send is logged and dropped. Create one
client and reuse it: each client runs its own background sender.

### Trace attribution

Inside a traced step these are filled in for you. Outside one, set them per call:

```python
resp = client.chat.completions.create(
    model="mock-gpt",
    messages=[...],
    trace_id=forgebench.new_trace_id(),  # group the calls of one turn (1-64 chars)
    user="customer-42",                   # the trace's user (your end user)
    session_id="checkout-7",              # groups traces into a session
    tags=["checkout"],                    # extra trace tags
    dimensions={"region": "eu"},          # key:value filter dimensions
    metadata={"experiment": "b"},
)
```

None of these reach the model provider. The server also honours a W3C
`traceparent` header when no `trace_id` is sent.

### Call lineage (who called what)

Every governed response carries a `call_id` — this call's row on the control
plane's ledger. Pass it as `parent_call_id` on the calls it *causes* and the
ledger records them as children: cost rolls up to the root, and the console
draws the run as a tree instead of a flat set of rows sharing a trace.
`trace_id` groups; `parent_call_id` structures.

```python
plan = client.chat.completions.create(model="mock-gpt", messages=[...])

# A follow-up turn caused by `plan` (a sub-agent's turn, the next step of a
# tool loop) — recorded as its child, inheriting its root.
step = client.chat.completions.create(
    model="mock-gpt",
    messages=[...],
    parent_call_id=plan.call_id,
)
```

The header is correlation only — it never affects whether a call is allowed or
what it costs, and an unknown or malformed value simply starts a new root. On
the streaming path the id rides the `X-Call-Id` response header instead.

### Workflows

A workflow is a named group of agents (steps) that one app runs in order. Register it once
(one agent and key per step, atomically), then drive it with `client.workflow`:

```python
me = client.whoami()
created = client.workflows.register(
    name="Question paper",
    owner_identity_id=me.identity_id,
    steps=[{"name": "grading", "model": "mock-gpt"}, {"name": "retry", "model": "mock-gpt"}],
    edges=[{"from": "grading", "to": "retry", "kind": "sequence"}],
)
keys = {c["step"]: c["credential"]["api_key"] for c in created["credentials"] if c["credential"]}  # shown once; a step that attaches an existing agent ({"agent_id": ...}) has none

wf = client.workflow("question-paper", keys=keys)
with wf.run() as run:
    run.step("grading").chat(model="mock-gpt", messages=[...])   # uses grading's key
    run.step("retry").chat(model="mock-gpt", messages=[...])     # parent_call_id = grading's call_id
    print(run.root_call_id)

client.workflows.checks("question-paper")   # wired? threaded? seeing traffic?
```

Each step call uses that step's own key and names the previous call of the run as its parent
(`X-Parent-Call`); the first call is a root. A call without a `call_id` (a stream not read yet, an old server) is skipped, so the next call
parents on the last known id. `AsyncForgebench` has the same surface
(`async with wf.run() as run`). Also: `workflows.list/get/update/archive/add_step/remove_step/add_edge/remove_edge`,
`workflows.suggestions()` (groups of existing agents the platform thinks form a workflow, from scanned code and observed calls),
`workflows.accept_suggestion(fingerprint, name=..., edges=...)` (existing agents become steps; no key is created) and `workflows.dismiss_suggestion(fingerprint)`,
and `client.agents.register(...)` (`POST /v1/agents/register`; `issue_credential=False` registers sealed).

### Tools, through the door

The control plane gates a model's `tool_calls` against this agent's allowlist;
your own MCP client executes them. Build the model's tool list from the live
allowlist, run what the gate let through, and report each outcome onto the
decision row it was gated on:

```python
tools = client.agent_tools.openai_schema()           # from GET /v1/agent-tools
turn = client.chat.completions.create(model="mock-gpt", messages=msgs,
                                      extra_body={"tools": tools})
msgs += client.agent_tools.dispatch(
    turn.choices[0].message.tool_calls,
    execute=lambda name, args: my_mcp.call(name, args),
    call_id=turn.call_id,
)
```

### Agent → agent (A2A tasks)

An agent bound to another by an operator can open a task on it through the
door — the callee runs wherever it runs, and its own calls hang under the task.

Configure the binding with your operator console session: open the caller's
**Calls** tab, select the callee, and grant it. The caller's owner can grant;
the callee's owner approves an incoming binding. Either owner can revoke it.
An admin can manage either side. The console shows actions permitted by your
current scope and ownership. Retired agents remain visible but cannot be
selected for a new binding; registered agents can be configured before first use.

For API setup, use a separate operator credential with `agents:write` and the
required ownership. Keep it out of the runtime. The agent credential needs an
approved binding to delegate; it does not need `agents:write`. A missing-scope
error during setup is not a reason to widen the runtime credential.

With the approved binding, use the runtime client:


```python
task = client.agents.call("qp-research", text="10 MCQs on photosynthesis",
                          data={"grade": 9}, parent_call_id=plan.call_id)
if task.state == "input_required":
    task = client.agents.call("qp-research", text="CBSE", context_id=task.context_id)
notes = task.artifact_text()
```

And to BE a callee with no inbound port (pull delivery):

```python
def handle(task):
    answer = client.chat.completions.create(model="mock-gpt",
        messages=[{"role": "user", "content": task.text}],
        parent_call_id=task.call_id)              # nests under the task
    return task.done(text=answer.choices[0].message.content)

client.agents.serve(handle)   # blocks; long-polls the door for this agent's tasks
```

### Agents

```python
agents = client.agents.list()
for a in agents:
    print(a.id, a.name, a.model)

# Create an agent.
agent = client.agents.create(
    name="Support bot",
    model="mock-gpt",
    system_prompt="You are a helpful support agent.",
)

# Run an agent. Agents execute through the runs subsystem, which routes back
# through the same governed chokepoint (budget re-gated per hop, metered,
# audited). wait=True blocks until the run reaches a terminal state.
run = client.agents.run(agent.id, input={"messages": [
    {"role": "user", "content": "Help me reset my password."},
]}, wait=True, timeout=30)
print(run.status, run.output)
```

### Runs

```python
run = client.runs.create(model="mock-gpt", input={"prompt": "hello"})
run = client.runs.get(run.id)
run = client.runs.wait(run.id)               # no total polling deadline
# client.runs.wait(run.id, timeout=30)       # stop waiting after an explicit deadline
print(run.status)
```

Sync and async run polling, including `agents.run(wait=True)`, has no total deadline by default. An explicit wait timeout stops polling without cancelling the run; the error retains its run ID so you can retrieve or wait again. Individual HTTP requests keep the configured client timeout and bounded retries. Polling deadlines are checked between those requests.


### The budget gate (HTTP 402)

The seed sets a deliberately low monthly limit so the pre-call gate trips after
a few calls — proving the budget is enforced *before* the provider is touched:

```python
from forgebench import BudgetExceededError

try:
    client.chat.completions.create(
        model="mock-gpt",
        messages=[{"role": "user", "content": "again"}],
    )
except BudgetExceededError as e:
    print("Budget gate fired before any provider call:", e.message, e.status_code)  # 402
```

#### Token caps

Tenants, models, agents and API keys can also carry **token caps** (monthly and
daily). Set them in the console, or pass `monthly_token_limit` /
`daily_token_limit` to `agents.register` and `monthly_token_limit` on workflow
steps. A call that would exceed one is rejected with the same 402 before the
provider is touched, as `TokenCapExceededError` — a subclass of
`BudgetExceededError`, so the handler above still catches it:

```python
from forgebench import TokenCapExceededError

try:
    client.chat.completions.create(model="mock-gpt", messages=[{"role": "user", "content": "again"}])
except TokenCapExceededError as e:
    # e.level: tenant | model | agent | key; e.period: monthly | daily
    print(e.level, e.period, f"{e.used_tokens}/{e.limit_tokens} tokens")
```

### Metering & budget state

```python
s = client.metering_summary()
print(f"spent ${s.spent_usd} / limit ${s.monthly_limit_usd} "
      f"(remaining ${s.remaining_usd})")
print(s.by_model)
```

### Governed skills on your own servers

An agent hosted by Forgebench gets its skills composed for it. An agent that runs
in your own process gets them through `SkillsHook`, using the **agent's own key**:

```python
from openai import OpenAI
from forgebench import Forgebench, SkillsHook

hook = SkillsHook(api_key="sk_agent_...")                  # reads only this agent's skills
client = hook.wrap(Forgebench(api_key="sk_agent_..."))     # or OpenAI(base_url=".../v1", ...)
client.chat.completions.create(model="...", messages=[{"role": "user", "content": "..."}])
```

Each wrapped call adds the agent's optional skills before your system prompt and
the workspace's mandatory skills after it under `# MANDATORY POLICY`, and sends
`X-Forgebench-Skills` so the call is attributed to those exact versions. The
manifest is cached and re-checked with an `ETag` every `refresh_seconds` (60 by
default). If Forgebench is unreachable the cached copy keeps working; with nothing
cached the hook raises `SkillsUnavailableError` rather than call the model without
its policy. Without `wrap`, use `hook.apply(messages)` and `hook.headers()`.

To pick up a change at once, register a webhook (`POST /v1/skills/webhooks`, admin)
and pass each delivery to the hook:

```python
@app.post("/forgebench-skills")
async def skills_changed(request: Request):
    hook.handle_webhook(await request.body(), request.headers.get("X-Forgebench-Signature"), WEBHOOK_SECRET)
    return {"ok": True}       # a bad signature raises WebhookVerificationError: return 401
```

`hook.write_files("./skills")` writes each skill as `<name>/SKILL.md` for runtimes
that load skills from disk. For asyncio code, `AsyncSkillsHook` has the same
methods (`await hook.apply(...)`; `wrap` works with `AsyncForgebench` and
`AsyncOpenAI`).

The gateway does not rely on the hook. With the agent's
`config["skill_hooks"]["enforcement"]` set to `inject`, a call missing a mandatory
skill gets it added; with `block`, it is refused with 403
`mandatory_skills_missing`.

### Who the end user of a chat is

For agents that answer chats on your own deployment. Your backend says who is chatting
and signs it; your tool server checks it before it reads anybody's data. The model never
sees it. Install the extra: `pip install "forgebench-sdk[agents]"`.

```python
from forgebench import ChatSigner

# The key: `forgebench agent key new backend.pem`. Its public half goes into your agents file, under `backends`.
signer = ChatSigner(open("backend.pem").read(), address="https://agents.example.com",
                    workspace=WORKSPACE_ID, environment="prod", agent=AGENT_ID)
statement = signer.open(end_user="user-812", subject={"customer": "4711"}, level="verified")
# → "statement" of POST /v1/agents/{agent}/sessions. For one use within 60 seconds: sign a new one for each try.
```

A deployment that answers 422 for `statement` does not take signed openings yet.

`level` has no default. Say `"verified"` only if the person has signed in with you; a phone
number alone is `"claimed"`. Every tool that needs the end user gets all of `subject`. Send ids as
text: a whole number above 2**53 - 1 is refused, because not every language reads it exactly.

```python
from forgebench import SubjectCheck, SubjectRefused, fetch_subject_keys

check = SubjectCheck(  # one per tool server; keep it
    issuer="https://agents.example.com", audience="https://orders.example.com/mcp",
    workspace=WORKSPACE_ID, environment="prod", accept="verified",
    keys=lambda: fetch_subject_keys("https://agents.example.com"))

who = check.check(params.get("_meta"), tool="list_orders")   # raises SubjectRefused: do not answer
orders = orders_of(who.subject["customer"])                  # never from the arguments
```

With the official MCP SDK the first argument is `ctx.request_context.meta`.

It refuses a statement for another server, tool or workspace, one that is older than 60
seconds, and one that was used before. With several processes, give `first_use` a shared
memory. `examples/agent_tool_server.py` is a complete server; `forgebench tool test` checks
yours.

### Voice (1.3.0)

```python
from forgebench import Forgebench, voice_headers, StreamError

client = Forgebench()
# Speech to text / text to speech (governed; session groups the Voice Conversation)
t = client.audio.transcriptions.create(open("clip.wav", "rb"), "gpt-4o-transcribe", session="conv-1")
s = client.audio.speech.create("tts-1", "Hello", "alloy", session="conv-1")   # s.audio, s.trace_id

# Tie your own pipeline's calls to one conversation (X-Forgebench-Session / -Turn / traceparent)
headers = voice_headers("conv-1", turn=2)

# Streaming agent run: dict events in server order
try:
    for event in client.agents.run(agent_id, message="hi", stream=True, session="conv-1"):
        ...
except StreamError as e:   # e.code, e.message
    ...

# Voice admin (policy needs admin to write; `update(**get())` round-trips)
policy = client.voice.policy.get()
client.voice.policy.update(**{**policy, "voice_trace_content": False})
client.voice.assets.update(asset_id, expires_at=None)   # explicit None clears a field
```

- **Errors:** pre-stream failures raise the usual typed errors (402
  `BudgetExceededError`, 403, 422 `ValidationError` for refusals such as
  `disclosure_missing`). Once a stream is open, an SSE `event: error` frame, or a
  stream that ends without `agent.run.completed` / `[DONE]`, raises `StreamError`
  (`code="stream_truncated"` for the latter) instead of ending silently.
- **Trace headers:** `TRACE_ID_HEADER` (`X-Trace-Id`) is the chat response header;
  `AUDIO_TRACE_ID_HEADER` (`X-Forgebench-Trace-Id`) is the `/v1/audio/*` one.
- **`voice_trace_content`** (policy, default off) gates whether gateway
  transcripts/TTS text AND your telemetry content are recorded on traces.

## Environments

Stages (dev, staging, prod) agents are placed in and promoted through. Reads work on any plan; writes need an
admin on a Team or Enterprise plan (402 `plan_required`).

```python
fb.environments.create(name="Dev")
fb.environments.create(name="Production", is_production=True)
fb.environments.list()  # {"environments": [...], "entitlement": {"allowed": True, ...}}

fb.agents.add_to_environment(agent_id, environment="dev")      # no environment yet: placed, same key
r = fb.agents.add_to_environment(agent_id, environment="prod") # a new instance; r["credential"]["api_key"] is shown once
fb.agents.environments(agent_id)                               # the agent in every environment, with drift
fb.agents.promote(agent_id, to="prod", dry_run=True)           # per-field outcomes; keys and budgets never carry
fb.agents.list(environment="prod")

fb.workflows.register(name="QP", owner_identity_id=me, steps=[...], environment="dev")
fb.workflows.place_environment("qp", environment="dev")
fb.workflows.promote("qp", from_environment="dev", to="prod", dry_run=True)
```

`AsyncForgebench` has the same methods.

## Async

```python
import asyncio
from forgebench import AsyncForgebench

async def main():
    async with AsyncForgebench(api_key="sk_...") as client:
        resp = await client.chat.completions.create(
            model="mock-gpt",
            messages=[{"role": "user", "content": "hello"}],
        )
        print(resp.choices[0].message.content)

        stream = await client.chat.completions.create(
            model="mock-gpt",
            messages=[{"role": "user", "content": "stream"}],
            stream=True,
        )
        async for chunk in stream:
            if chunk.choices[0].delta.content:
                print(chunk.choices[0].delta.content, end="")

asyncio.run(main())
```

## Errors

All errors derive from `forgebench.ForgebenchError`:

| Exception                 | HTTP | Meaning                                        |
| ------------------------- | ---- | ---------------------------------------------- |
| `AuthenticationError`     | 401  | Missing / invalid / revoked API key            |
| `BudgetExceededError`     | 402  | Pre-call budget gate fired (no tokens spent)   |
| `PermissionDeniedError`   | 403  | Authenticated but lacking role/scope           |
| `NotFoundError`           | 404  | Resource not found / not visible to tenant     |
| `ConflictError`           | 409  | Conflicting state                              |
| `ValidationError`         | 422  | Request body rejected by the control plane     |
| `RateLimitError`          | 429  | Too many requests (auto-retried up to `max_retries`) |
| `ServerError`             | 5xx  | Control-plane error (reads and chat auto-retried; other writes never) |
| `ForgebenchConnectionError`   | —    | Network failure reaching the control plane     |

Each `APIError` carries `.status_code`, `.code`, `.message`, `.body`, and
`.request_id`.

## Configuration

`Forgebench(...)` / `AsyncForgebench(...)` accept:

- `api_key` — bearer `sk_...` key (default: `$FORGEBENCH_API_KEY`).
- `base_url` — where the app talks: the control plane, or your data plane if the workspace has one (default: `$FORGEBENCH_BASE_URL` or `https://api.forgebench.ai`; use `http://localhost:8000` for local dev).
- `control_url` — the control plane, only for a workspace with a data plane (default: `$FORGEBENCH_CONTROL_URL`; see below).
- `timeout` — per-request timeout in seconds (default `60`).
- `max_retries` — bounded retries with backoff (default `2`). Reads retry on
  `408`/`425`/`429`/`5xx`, read timeouts and network errors (shared contract:
  [`sdk-contract/RETRY.md`](../sdk-contract/RETRY.md); trace batches retry like reads). Other writes (`POST`/`PATCH`)
  retry only on `429` or a failed connect — never on a `5xx` or a dropped
  connection, since the call may already have run.
  Chat is the exception: each `chat.completions.create` sends one
  `Idempotency-Key` (a uuid4, or yours from `extra_headers`) on every retry,
  so it retries like a read and is never billed twice. A retry of a call that
  already completed gets the stored response back (`Idempotent-Replayed: true`)
  or a `ConflictError` (409). A 409 `idempotency_key_in_flight` (the first call
  is still running) is retried after its `Retry-After`; `idempotency_key_completed`
  / `_reused` never are. The error carries the key as `idempotency_key`. A stream
  retries only before it opens.
- `default_headers` — extra headers merged into every request (an
  `Idempotency-Key` here is ignored with a warning: pass it per call).
- `http_client` — bring your own `httpx.Client` / `httpx.AsyncClient`.

Client-supplied `api_key` / `api_base` are never manufactured by the SDK; the
chokepoint strips them server-side regardless. Provider credentials live only in
Forgebench's per-tenant encrypted vault.

## Workspaces with a data plane (1.5.0)

If your workspace runs its own data plane, the app has two addresses:

```bash
export FORGEBENCH_BASE_URL=https://forgebench.internal.example.com   # your data plane
export FORGEBENCH_CONTROL_URL=https://api.forgebench.ai              # the control plane
```

(or `Forgebench(base_url=..., control_url=...)`, the same on `SkillsHook`.)

- **To `base_url`:** chat, audio, agent tools, tracing and `whoami`. Your prompts and traces go there.
- **To `control_url`:** `agents.*` (apart from the runs and tasks below), `workflows.*`,
  `environments.*`, `skills.*` and `SkillsHook`, `voice.*` administration and `metering_summary`. Also reading a
  run or task it already holds: `runs.get`, `runs.wait` and `agents.task`.
- **Not available on your own deployment yet:** `agents.run` with a `message`, and a pinned run (`runs.create` with
  `deployment_version_id`), raise `FeatureNotOnDataPlaneError`.
- **Agent runs** (`runs.create`/`get`/`wait` and `agents.run` without a `message`) go to `base_url` when your data
  plane's `/health` lists `agent_runs`. Only agents bound to AgentCore run there. When it does not list them,
  `runs.get` and `runs.wait` read from `control_url` and creating a run raises `FeatureNotOnDataPlaneError`, sending
  nothing. A run made before your workspace moved is not on your plane, so `runs.get` then reads it from
  `control_url`; only the run id goes there. The client keeps the list for its life: restart running apps after
  agent runs are turned on. A run is never resent for you after a timeout, a dropped connection or a `5xx`, because
  the agent may have acted already.
- **Agent tasks** (`agents.call`/`task`/`cancel`/`next_task`/`reply`/`serve`) go to `base_url` when your data
  plane's `/health` lists `agent_tasks`. When it does not, `agents.task` reads from `control_url` and the others
  raise `FeatureNotOnDataPlaneError`, sending nothing. A task opened before your workspace moved is not on your
  plane, so `agents.task` then reads it from `control_url`. The client keeps the list for its life: restart running
  apps after agent tasks are turned on.
  That read of an old task sends the callee's name and the task id, never content, to `control_url`; an app that needs
  no old tasks, and no other control-plane method, can leave `control_url` out.
  If `control_url` cannot be reached, or answers an error such as 401 or 5xx, that read ends with your plane's own
  "not found" or refusal.
  And while your plane cannot be reached, reading an older run or task fails too, although the control plane holds it.

Your plane can refuse a run: `PermissionDeniedError` (`code` `feature_not_on_data_plane`: not turned on for this
workspace; `agent_runs_stopped`: no new runs; `agent_invoke_refused`: this key may not run this agent), `ConflictError`
(`agent_not_on_runtime`, `runtime_halted`, `runtime_not_allowed`, `agent_run_storage_full`), `APIError` (413,
`agent_run_input_too_large`) or `ServerError` (503: `agent_runtime_busy`, send it again shortly;
`agent_runtime_unavailable`, ask your administrator).

Your plane can refuse a task: `PermissionDeniedError` (`code` `feature_not_on_data_plane`: not turned on for this
workspace; `agent_tasks_stopped`: no new tasks), `ServerError` (`agent_tasks_recovering`: send it again in a minute,
it is not resent for you) or `ConflictError` (`agent_task_storage_full`, `push_delivery_not_on_data_plane`). `serve`
raises a refused claim and stops.

A control address needs a base address too: `control_url` without `base_url` is refused, and only
`FORGEBENCH_CONTROL_URL=https://api.forgebench.ai` alone keeps working, with a warning. `FORGEBENCH_CONTROL_URL` wins
even when the `base_url` you pass is not a data plane, so unset it for local use.

The key is sent only to these two addresses. Without `control_url`, a control-plane method raises
`ControlURLRequiredError` and is not sent. To tell, the SDK asks an `https` `base_url` other than
`api.forgebench.ai` for its `/health`, without the key, before the first such, task or run method, and keeps the
answer for the life of the client. A check that gets no answer, a `429` or a `5xx` is repeated on the next call; one
that is refused or unreadable (a login page, say) is repeated after 60 seconds. A proxy in front of your data plane
must let `/health` through. If you have no data plane, you don't need `control_url`.

A control plane that refuses a call for a workspace with a data plane raises `WorkspaceOnDataPlaneError` (403);
`data_plane_origin` names the address to use as `base_url`. The SDK does not resend the call there.

## Full example

A complete, runnable script lives at
[`examples/quickstart.py`](examples/quickstart.py). From within this directory:

```bash
export FORGEBENCH_API_KEY=sk_...
python examples/quickstart.py
```

## Development

From within this directory:

```bash
pip install -e ".[dev]"
pytest          # offline unit tests (HTTP mocked with respx)
```

## License

Apache-2.0 — permissive, passes the Forgebench dependency license gate. The sole
runtime dependency, `httpx`, is BSD-3-Clause.

### CrewAI and LangGraph agents

In SDK 1.4.0 and later, use `forgebench.frameworks.AgentConnection` to configure
one model client per
agent with that agent's credential and explicit conversation/run identity.
It accepts the gateway root or `/v1` and avoids process-wide environment changes.
See [first onboarding and coverage](FRAMEWORKS.md) and the
[runnable two-agent example](examples/framework_agents.py). Framework packages
are optional; install `langgraph langchain-openai` or `crewai[litellm]` separately.

If your installed release does not include `AgentConnection`, use the
[framework-native setup](https://forgebench.ai/docs/frameworks) instead.

## Content-free external telemetry

This optional adapter projects spans before transmission. It replaces names,
resources and scope metadata, removes events, links, status descriptions and
arbitrary attributes, and keeps structural IDs, timing, kind and status. It keeps
only the allowed `operation.kind` and `transport` attributes plus its schema
marker on the wire. The ingest API discards all attributes before storage.
Do not encode secrets or customer data in trace IDs or span IDs.

Install from the SDK source containing `otel-content-free` in `pyproject.toml`.
The current source is SDK 1.5.0 with OTel 1.38.0 pinned in this extra. From this
package directory:

```bash
python -m pip install '.[otel-content-free]'
```

The base SDK needs only httpx. Installing it without this extra does not install
OTel. Use the [telemetry setup](https://forgebench.ai/docs/integrate/agents#send-content-free-telemetry)
to create a telemetry-only key on your existing Agent. Keep its normal runtime
key. Copy **Exporter endpoint** from the Console's Agent **Connect → Telemetry**
section into `FORGEBENCH_TELEMETRY_ENDPOINT`, including the full
`/v1/external-telemetry/traces` path. Set `FORGEBENCH_TELEMETRY_KEY` to the
separate exporter secret. Telemetry and external connection metadata use the
control plane; keep `FORGEBENCH_BASE_URL` on your model/MCP runtime gateway,
which may use a dedicated data plane. Your runtime owns all execution.

```python
import os
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import BatchSpanProcessor
from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter
from opentelemetry.exporter.otlp.proto.http import Compression
from forgebench.tracing.otel_content_free import ContentFreeExporter

exporter = ContentFreeExporter(OTLPSpanExporter(
    endpoint=os.environ["FORGEBENCH_TELEMETRY_ENDPOINT"],
    headers={"Authorization": "Bearer " + os.environ["FORGEBENCH_TELEMETRY_KEY"]},
    compression=Compression.NoCompression,
    timeout=10,
))
provider = TracerProvider()
provider.add_span_processor(BatchSpanProcessor(exporter, max_export_batch_size=64))
tracer = provider.get_tracer("customer-runtime")
try:
    with tracer.start_as_current_span("agent-step") as span:
        span.set_attribute("operation.kind", "agent")
        trace_id = format(span.get_span_context().trace_id, "032x")
        # Run your own agent code here. Do not add secrets to span metadata.
    provider.force_flush()
finally:
    provider.shutdown()
```

The API accepts uncompressed OTLP HTTP protobuf, up to 64 KiB and 128 spans per
request. Keep batches small enough for both limits. `trace_id` is the 32-character
lowercase hex ID used to query `/v1/external-telemetry/receipts` with an authorized
trace-reader credential. The exporter key cannot read receipts, call models,
route MCP tools, submit connection reports or manage keys.

A successful export means structural telemetry was accepted, not that your code
or a remote mutation succeeded. Receipts expire after seven days. Agent or tenant
erasure removes these operational records, while billing and audit have separate
retention. The adapter provides standard OTel export, without automatic instrumentation for each agent framework.

Rotate with `POST /v1/keys/{id}/rotate`, using a permitted management credential.
Rotation returns a new secret for the same key ID and invalidates the old secret
immediately, without changing the runtime key. Update the exporter secret and
recreate this exporter or restart its process. Its constructor captures the
header value and does not reload environment variables. Revoke with
`POST /v1/keys/{id}/revoke`. Agent-wide revocation or retirement invalidates both
purposes, and restoration does not reactivate old keys.
