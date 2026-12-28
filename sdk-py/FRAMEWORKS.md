# CrewAI and LangGraph

`AgentConnection` is available in Python SDK 1.4.0 and later. It creates a model
client with one agent's credential and explicit conversation and run identifiers.
Install the optional framework packages separately: `langgraph langchain-openai`
or `crewai[litellm]`.

If your installed SDK does not include `AgentConnection`, follow the
[framework-native setup guide](https://forgebench.ai/docs/frameworks). That path
uses the framework's own client and does not require this SDK helper.

## Connect each agent

Register each agent, assign an owner and budget, and put its key in your
application's secret store. Use a model allowed by the agent key and available
in your workspace. Create a connection for each participating agent at the
start of the run:

```python
import os
from uuid import uuid4
from forgebench import AgentConnection

run_id = uuid4().hex
session_id = os.environ["CONVERSATION_ID"]


def connection(key_variable):
    return AgentConnection(
        api_key=os.environ[key_variable],
        base_url=os.environ["FORGEBENCH_BASE_URL"],
        session_id=session_id,
        trace_id=run_id,
    )


researcher = connection("RESEARCHER_KEY")
writer = connection("WRITER_KEY")
model = os.environ["FORGEBENCH_MODEL"]

# Use these in the corresponding LangGraph nodes.
researcher_model = researcher.langgraph_model(model)
writer_model = writer.langgraph_model(model)

# For CrewAI, create models with researcher.crewai_model(model) and
# writer.crewai_model(model), then assign them to the corresponding Agent(llm=...).
```

The helper accepts a gateway root or a URL ending in `/v1`. Use your existing
conversation identifier, and a new run identifier for each run. Pass the same
identifiers to its participating agents. Do not change process-wide OpenAI
credentials between concurrent agents.

The [two-agent example](examples/framework_agents.py) shows both framework paths.
Its default `mock-gpt` checks connectivity without an external provider; the keys
must allow it. Set `FORGEBENCH_MODEL` to your configured model before using the
integration with a real provider.

## Report an external release

Pass your release identifier when constructing each agent’s connection. Both
framework adapters send it as `X-Agent-Version` on model calls:

```python
researcher = AgentConnection(
    api_key=os.environ["RESEARCHER_KEY"],
    base_url=os.environ["FORGEBENCH_BASE_URL"],
    session_id=session_id,
    trace_id=run_id,
    agent_version=os.environ["RESEARCHER_RELEASE"],
)
```

Set the value at build or deployment time, for example to the Git commit of the
code that will run. Use 1–64 printable ASCII characters with no surrounding
whitespace. An image’s 64 hexadecimal digest characters fit without the
`sha256:` prefix. Omit the argument when the deployed revision is unknown.

The agent’s **Versions** tab shows the labels its credential has reported.
A repository scan records the scanned commit and matches agents by framework,
declared name and source location. Editing a prompt can leave the onboarding
plan empty. Renaming a declaration can register a new agent, while removing a
declaration leaves the earlier registration in the inventory. Review its callers
before retiring it. Your deployment system still selects and rolls back the
external code. The reported label alone cannot verify the running image.

## Check the result

Run your application, then inspect each agent's **Activity this cycle** and spend
in Agents. Check that each participating agent has its own model activity.
In a non-production environment, pause one agent, confirm its next model call is
refused, then resume it and confirm the call succeeds.

A shared trace groups model calls. It does not create parent-call links, govern
local Python tools, or configure framework handoffs. Connect MCP and A2A calls
through their respective integrations. Configure secondary model clients,
including a CrewAI manager or function-calling model, separately.

The helper configures chat model clients. It does not configure embeddings,
memory providers, or JavaScript frameworks. The model clients disable automatic
retries so the application receives governance errors directly.

See [framework setup and troubleshooting](https://forgebench.ai/docs/frameworks)
for native client configuration, error responses, and coverage boundaries.

## Run the sample from Docker against a hosted workspace

From the repository root, build the Linux runtime image with both frameworks and the source SDK.

```sh
docker build -f scripts/verification/framework-runtime.Dockerfile -t fb-agent-runtime:local .
```

Set `FORGEBENCH_BASE_URL` to the workspace's HTTPS API origin, `FORGEBENCH_MODEL` to a model the agent may call, and `FORGEBENCH_API_KEY` to its runtime credential. Each container runs the researcher and writer steps as one registered agent. Both steps share its budget and attribution. Each invocation makes metered model calls.

```sh
for framework in langgraph crewai; do
  printf '%s\n' "$FORGEBENCH_API_KEY" | docker run --rm -i --pull=never \
    -e FORGEBENCH_BASE_URL -e FORGEBENCH_MODEL \
    -e "CONVERSATION_ID=framework-$(uuidgen)" fb-agent-runtime:local "$framework"
done
```

To test registration and lifecycle changes on a running candidate, use a dedicated workspace with lifecycle enabled and a credential authorized to register, rotate, pause and remove the test agent. Set `FORGEBENCH_ADMIN_KEY` on the host. Only the generated agent credential enters the runtime containers.

```sh
python scripts/verification/hosted_framework_lifecycle.py \
  --runtime-image fb-agent-runtime:local --base-url "$FORGEBENCH_BASE_URL" \
  --tenant-id "$WORKSPACE_ID" --owner-id "$OWNER_ID" --model "$FORGEBENCH_MODEL" \
  --evidence lifecycle-result.json
```

If you have independently verified the deployed control-plane build, pass it with `--control-plane-build`. The report records this separately from the local runtime image digest. An unknown server build is recorded as null.

The driver needs `httpx` on the host. It verifies the tenant ID before creating an agent with a one-day key and a USD 1 monthly cap. It checks the readiness projection and agent usage after first calls, pause, resume and credential rotation. Every LangGraph run must contribute exactly two metered calls. CrewAI must contribute at least two. If registration commits but the response is lost, the driver looks up the unique run tag in the verified workspace, checks the exact agent name and owner, and removes that agent before reporting the interrupted run. It records the workspace, run tag and owner before issuing registration so an operator can reconcile an unresolved outcome. It deletes the new agent and verifies removal. A checkout predating the readiness projection cannot complete this acceptance test.

To verify independent credentials and model changes across four agent identities, run the [isolated four-agent lifecycle fixture](../../apps/control-plane/tests/formal/four_agent_lifecycle/README.md). It covers all 16 CrewAI and LangGraph assignments and exercises a fifth role before and after registration.
