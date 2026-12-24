"""Every SDK method, checked against the server's route list (packages/route-contract/routes.json).

The list is not copied to the public SDK repository, so these tests skip there.
"""

import inspect
import json
import re
from pathlib import Path

import httpx
import pytest

from forgebench import (
    AsyncForgebench,
    ControlURLRequiredError,
    FeatureNotOnDataPlaneError,
    Forgebench,
    SkillsHook,
    TaskReply,
    TracingConfig,
)

CONTRACT = Path(__file__).parents[2] / "route-contract" / "routes.json"
pytestmark = pytest.mark.skipif(not CONTRACT.exists(), reason="the route list is not shipped with the public SDKs")

PLANE, CONTROL = "https://plane.internal.test", "https://control.test"
MESSAGES = [{"role": "user", "content": "hi"}]

# One call per public method; a method missing here fails test_every_method_is_listed.
CALLS = {
    "chat.completions.create": lambda c: c.chat.completions.create(messages=MESSAGES),
    "audio.speech.create": lambda c: c.audio.speech.create("m", "hi", "v"),
    "audio.transcriptions.create": lambda c: c.audio.transcriptions.create(b"x", "m"),
    "voice.policy.get": lambda c: c.voice.policy.get(),
    "voice.policy.update": lambda c: c.voice.policy.update(),
    "voice.assets.list": lambda c: c.voice.assets.list(),
    "voice.assets.create": lambda c: c.voice.assets.create(provider="p", provider_voice_id="v", display_name="d", kind="k"),
    "voice.assets.update": lambda c: c.voice.assets.update("x1", display_name="d"),
    "voice.assets.revoke": lambda c: c.voice.assets.revoke("x1"),
    "voice.consents.list": lambda c: c.voice.consents.list(),
    "voice.consents.create": lambda c: c.voice.consents.create(subject_name="s", purpose="p", scope="s"),
    "voice.consents.revoke": lambda c: c.voice.consents.revoke("x1"),
    "agents.list": lambda c: c.agents.list(),
    "agents.create": lambda c: c.agents.create(name="n", owner_identity_id="o"),
    "agents.register": lambda c: c.agents.register(name="n", owner_identity_id="o"),
    "agents.environments": lambda c: c.agents.environments("x1"),
    "agents.add_to_environment": lambda c: c.agents.add_to_environment("x1", environment="qa"),
    "agents.promote": lambda c: c.agents.promote("x1", to="prod"),
    "agents.run": [
        lambda c: c.agents.run("x1", message="hi"),
        lambda c: c.agents.run("x1", message="hi", stream=True),
        lambda c: c.agents.run("x1", input={}),
    ],
    "agents.call": lambda c: c.agents.call("x1", text="hi"),
    "agents.task": lambda c: c.agents.task("x1", "t1"),
    "agents.cancel": lambda c: c.agents.cancel("x1", "t1"),
    "agents.next_task": lambda c: c.agents.next_task(),
    "agents.reply": lambda c: c.agents.reply("t1", TaskReply("completed")),
    "agents.serve": lambda c: c.agents.serve(lambda task: "ok", max_tasks=1),
    "runs.create": [
        lambda c: c.runs.create(agent_id="x1"),
        lambda c: c.runs.create(deployment_id="d1", deployment_version_id="v1"),
    ],
    "runs.get": lambda c: c.runs.get("x1"),
    "runs.wait": lambda c: c.runs.wait("x1", timeout=0),
    "workflows.list": lambda c: c.workflows.list(),
    "workflows.get": lambda c: c.workflows.get("w"),
    "workflows.checks": lambda c: c.workflows.checks("w"),
    "workflows.register": lambda c: c.workflows.register(name="n", owner_identity_id="o", steps=[]),
    "workflows.place_environment": lambda c: c.workflows.place_environment("w", environment="qa"),
    "workflows.promote": lambda c: c.workflows.promote("w", from_environment="qa", to="prod"),
    "workflows.suggestions": lambda c: c.workflows.suggestions(),
    "workflows.accept_suggestion": lambda c: c.workflows.accept_suggestion("f"),
    "workflows.dismiss_suggestion": lambda c: c.workflows.dismiss_suggestion("f"),
    "workflows.update": lambda c: c.workflows.update("w", name="n"),
    "workflows.archive": lambda c: c.workflows.archive("w"),
    "workflows.add_step": lambda c: c.workflows.add_step("w", name="s"),
    "workflows.remove_step": lambda c: c.workflows.remove_step("w", "s"),
    "workflows.add_edge": lambda c: c.workflows.add_edge("w", from_step="a", to_step="b", kind="task"),
    "workflows.remove_edge": lambda c: c.workflows.remove_edge("w", "e1"),
    "environments.list": lambda c: c.environments.list(),
    "environments.create": lambda c: c.environments.create(name="n"),
    "environments.update": lambda c: c.environments.update("qa", name="n"),
    "environments.reorder": lambda c: c.environments.reorder(["qa"]),
    "environments.delete": lambda c: c.environments.delete("qa"),
    "agent_tools.list": lambda c: c.agent_tools.list(),
    "agent_tools.openai_schema": lambda c: c.agent_tools.openai_schema(),
    "agent_tools.report": lambda c: c.agent_tools.report(call_id="c", tool_name="t"),
    "agent_tools.dispatch": lambda c: c.agent_tools.dispatch(
        [{"id": "1", "function": {"name": "t", "arguments": "{}"}}], lambda n, a: "ok", call_id="c"),
    "account.whoami": lambda c: c.account.whoami(),
    "account.metering_summary": lambda c: c.account.metering_summary(),
    "skills.list": lambda c: c.skills.list(),
    "skills.get": lambda c: c.skills.get("s"),
    # The second entry answers "no such skill", to reach the routes that create one.
    "skills.create_version": lambda c: c.skills.create_version("s", skill_md="b", description="d"),
    "skills.set_labels": lambda c: c.skills.set_labels("s", 1, ["production"]),
}

# Enough of every shape that a method with two requests reaches the second.
REPLY = {"id": "x1", "skill_id": "k1", "version": 1, "name": "n", "repository": "default",
         "install_name": "n", "state": "completed", "status": "succeeded"}


def routes():
    out = []
    for key, side in json.loads(CONTRACT.read_text())["routes"].items():
        method, template = key.split(" ", 1)
        pattern = re.sub(r"\\\{[^}]*:path\\\}", ".+", re.escape(template))
        out.append((method, re.compile(re.sub(r"\\\{[^}]*\\\}", "[^/]+", pattern)), template, side))
    # A literal segment beats a parameter: /v1/agents/me/... before /v1/agents/{id}.
    return sorted(out, key=lambda r: r[2].count("{"))


FEATURE_SIDES = ("agent_tasks", "agent_runs")


def side_of(method, path, *, listed=False):
    for verb, pattern, _, side in routes():
        if verb == method and pattern.fullmatch(path):
            if side not in FEATURE_SIDES:
                return side
            if listed:
                return "data"
            # The stub plane lists no features, so tasks and runs are not there; one already held is read from control.
            return "control" if method == "GET" and not path.endswith("/next") else "not_on_plane"
    raise AssertionError(f"{method} {path} is not a route the server has")


def send(name_call, *, plane, listed=False):
    """The requests a method made and the local error it raised, if any."""
    seen = []
    missing = [True]

    def handler(request):
        if request.url.path == "/health":
            features = list(FEATURE_SIDES) if listed else []
            return httpx.Response(200, json={"own_data_plane": plane, "features": features})
        seen.append(request)
        if request.url.path.endswith("/skills/resolve") and missing[0]:
            missing[0] = False
            if name_call[0] == "skills.create_version":
                return httpx.Response(404)
        return httpx.Response(200, json=REPLY)

    kwargs = {"base_url": PLANE, "control_url": CONTROL} if plane else {"base_url": CONTROL}
    client = Forgebench("sk", http_client=httpx.Client(transport=httpx.MockTransport(handler)),
                        tracing=TracingConfig(enabled=False), **kwargs)
    try:
        result = name_call[1](client)
        if inspect.isgenerator(result):
            next(result, None)
    except (ControlURLRequiredError, FeatureNotOnDataPlaneError) as exc:
        return seen, exc
    except Exception:  # noqa: BLE001 - the stub reply need not parse; the requests are what is checked
        pass
    return seen, None


def cases():
    for name, calls in CALLS.items():
        for i, call in enumerate(calls if isinstance(calls, list) else [calls]):
            yield pytest.param((name, call), id=f"{name}-{i}")


@pytest.mark.parametrize("listed", [False, True], ids=["features_off", "features_on"])
@pytest.mark.parametrize("case", cases())
def test_method_goes_to_the_side_the_route_list_says(case, listed):
    # Without a plane: record which routes the method uses, all of them on the one address.
    without, error = send(case, plane=False)
    if case[0] != "agents.serve":
        assert without and error is None
    assert {r.url.host for r in without} == {"control.test"}
    sides = [side_of(r.method, r.url.path, listed=listed) for r in without]

    seen, error = send(case, plane=True, listed=listed)
    if "not_on_plane" in sides:
        assert isinstance(error, FeatureNotOnDataPlaneError) and not seen
        return
    assert error is None
    expected = {"control": "control.test", "data": "plane.internal.test", "either": "plane.internal.test"}
    assert [(r.url.path, r.url.host) for r in seen] == [
        (r.url.path, expected[side]) for r, side in zip(without, sides)
    ]


def test_skills_hook_manifest_is_a_control_route():
    assert side_of("GET", "/v1/skills/agent-manifest") == "control"
    assert SkillsHook  # its address is checked in test_two_addresses


def test_trace_batches_are_a_data_route():
    assert side_of("POST", "/v1/observations/batch") == "data"


def public_methods(obj, prefix=""):
    for name in dir(obj):
        if name.startswith("_"):
            continue
        value = getattr(obj, name)
        if inspect.ismethod(value):
            yield prefix + name
        elif type(value).__module__.startswith("forgebench"):
            yield from public_methods(value, f"{prefix}{name}.")


@pytest.mark.parametrize("cls", [Forgebench, AsyncForgebench])
def test_every_method_is_listed(cls):
    client = cls("sk", tracing=TracingConfig(enabled=False))
    found = set()
    for name in ("chat", "audio", "voice", "agents", "runs", "workflows", "environments",
                 "agent_tools", "account", "skills"):
        found |= set(public_methods(getattr(client, name), f"{name}."))
    assert found == set(CALLS)
    # A new resource group must be added above too.
    groups = {k for k, v in vars(client).items() if not k.startswith("_")}
    assert groups == {name.split(".")[0] for name in CALLS}
