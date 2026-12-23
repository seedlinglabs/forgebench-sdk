"""An app with a data plane has two addresses (FB-2193): base_url (the plane) and control_url."""

import httpx
import pytest
import respx

from forgebench import (
    AsyncForgebench,
    AsyncSkillsHook,
    BaseURLRequiredError,
    ControlURLRequiredError,
    FeatureNotOnDataPlaneError,
    Forgebench,
    PermissionDeniedError,
    SkillsHook,
    TracingConfig,
    WorkspaceOnDataPlaneError,
    _planes,
)

PLANE = "https://plane.internal.test"
CONTROL = "https://control.test"
NO_TRACING = TracingConfig(enabled=False)


@pytest.fixture(autouse=True)
def _env(monkeypatch):
    for name in ("FORGEBENCH_BASE_URL", "FORGEBENCH_CONTROL_URL", "FORGEBENCH_API_KEY"):
        monkeypatch.delenv(name, raising=False)


class Server:
    """Records every request. ``PLANE`` says it is a data plane; no other host does."""

    def __init__(self, reply=None, health=None):
        self.requests = []
        self.reply = reply or (lambda request: httpx.Response(200, json={"tenant_id": "t1", "auth_method": "api_key"}))
        self.health = health

    def __call__(self, request):
        self.requests.append(request)
        if request.url.path == "/health":
            if self.health:
                return self.health(request)
            return httpx.Response(200, json={"status": "ok", "own_data_plane": request.url.host == "plane.internal.test"})
        return self.reply(request)

    @property
    def calls(self):
        return [f"{r.method} {r.url.host}{r.url.path}" for r in self.requests]


def client(server, **kwargs):
    kwargs.setdefault("tracing", NO_TRACING)
    return Forgebench("sk_test", http_client=httpx.Client(transport=httpx.MockTransport(server)), **kwargs)


def aclient(server, **kwargs):
    kwargs.setdefault("tracing", NO_TRACING)
    return AsyncForgebench("sk_test", http_client=httpx.AsyncClient(transport=httpx.MockTransport(server)), **kwargs)


def chat(fb):
    return fb.chat.completions.create(messages=[{"role": "user", "content": "hi"}])


@pytest.mark.parametrize("from_env", [False, True], ids=["argument", "environment"])
def test_control_methods_use_control_url_and_the_rest_use_base_url(monkeypatch, from_env):
    server = Server()
    if from_env:
        monkeypatch.setenv("FORGEBENCH_CONTROL_URL", CONTROL)
    fb = client(server, base_url=PLANE, **({} if from_env else {"control_url": CONTROL}))
    fb.environments.list()
    fb.voice.policy.get()
    chat(fb)
    fb.agent_tools.list()
    fb.account.whoami()
    assert server.calls == [
        "GET control.test/v1/environments",
        "GET control.test/v1/voice/policy",
        "POST plane.internal.test/v1/chat/completions",
        "GET plane.internal.test/v1/agent-tools",
        "GET plane.internal.test/v1/auth/whoami",
    ]


def test_the_argument_wins_over_the_environment(monkeypatch):
    monkeypatch.setenv("FORGEBENCH_CONTROL_URL", "https://from-env.test")
    server = Server()
    client(server, base_url=PLANE, control_url=CONTROL).environments.list()
    assert server.calls == ["GET control.test/v1/environments"]


def test_on_a_plane_without_control_url_the_call_is_never_sent():
    server = Server()
    fb = client(server, base_url=PLANE)
    with pytest.raises(ControlURLRequiredError, match="control_url.*FORGEBENCH_CONTROL_URL"):
        fb.environments.create(name="qa")
    with pytest.raises(ControlURLRequiredError):
        fb.agents.list()
    # One keyless check of the address, once per client; the calls themselves never left.
    assert server.calls == ["GET plane.internal.test/health"]
    assert "authorization" not in server.requests[0].headers


async def test_on_a_plane_without_control_url_async():
    server = Server()
    fb = aclient(server, base_url=PLANE)
    for _ in range(2):
        with pytest.raises(ControlURLRequiredError):
            await fb.workflows.list()
    assert server.calls == ["GET plane.internal.test/health"]


async def test_async_client_splits_the_two_addresses():
    server = Server()
    fb = aclient(server, base_url=PLANE, control_url=CONTROL)
    await fb.environments.list()
    await fb.agent_tools.list()
    assert server.calls == ["GET control.test/v1/environments", "GET plane.internal.test/v1/agent-tools"]


@pytest.mark.parametrize("base_url", [None, "https://api.forgebench.ai/"], ids=["default", "explicit"])
def test_the_hosted_address_costs_no_extra_request(base_url):
    server = Server()
    fb = client(server, base_url=base_url)
    fb.environments.list()
    fb.environments.list()
    assert server.calls == ["GET api.forgebench.ai/v1/environments"] * 2


def test_another_address_without_a_plane_is_checked_once_and_keeps_base_url():
    server = Server()
    fb = client(server, base_url="https://self-hosted.test")
    chat(fb)
    fb.account.whoami()
    assert [c for c in server.calls if c.endswith("/health")] == []  # model calls never check
    fb.environments.list()
    fb.environments.list()
    assert server.calls[2:] == ["GET self-hosted.test/health"] + ["GET self-hosted.test/v1/environments"] * 2


def test_an_http_address_cannot_be_a_plane_and_is_never_asked():
    server = Server()
    fb = client(server, base_url="http://localhost:8000")
    fb.environments.list()
    assert server.calls == ["GET localhost/v1/environments"]


@pytest.mark.parametrize("answer", ["unreachable", "not_found", "not_json"])
def test_an_address_that_cannot_be_checked_behaves_as_before(answer):
    def health(request):
        if answer == "unreachable":
            raise httpx.ConnectError("no route", request=request)
        return httpx.Response(404) if answer == "not_found" else httpx.Response(200, text="ok")

    server = Server(health=health)
    fb = client(server, base_url="https://self-hosted.test")
    fb.environments.list()
    assert server.calls[-1] == "GET self-hosted.test/v1/environments"


def test_a_failed_check_is_retried_on_the_next_call():
    answers = [httpx.Response(503), httpx.Response(200, json={"own_data_plane": True})]
    server = Server(health=lambda request: answers.pop(0))
    fb = client(server, base_url=PLANE)
    fb.environments.list()
    with pytest.raises(ControlURLRequiredError):
        fb.environments.list()


@pytest.mark.parametrize("kwargs", [{"control_url": CONTROL}, {}], ids=["with_control_url", "without"])
def test_runs_and_agent_tasks_are_not_sent_from_a_plane(kwargs):
    server = Server()
    fb = client(server, base_url=PLANE, **kwargs)
    for call in (
        lambda: fb.runs.create(input={"secret": 1}),
        lambda: fb.runs.create(input={"secret": 1}, agent_id="a1"),
        lambda: fb.agents.run("a1", input={}),
        lambda: fb.agents.run("a1", message="a prompt"),  # carries content: never to the control plane
        lambda: list(fb.agents.run("a1", message="a prompt", stream=True)),  # a stream sends on first read
        lambda: fb.agents.call("billing", text="hi"),
        lambda: fb.agents.cancel("billing", "t1"),
        lambda: fb.agents.next_task(),
        lambda: fb.agents.serve(lambda task: "ok", max_tasks=1),
    ):
        with pytest.raises(FeatureNotOnDataPlaneError) as caught:
            call()
        assert caught.value.code == "feature_not_on_data_plane"
        assert "not available on your own deployment yet" in str(caught.value)
    assert server.calls == ["GET plane.internal.test/health"]


def test_reading_a_run_or_task_goes_to_the_control_plane():
    """The control plane already holds it, and the request carries only its id."""
    server = Server()
    fb = client(server, base_url=PLANE, control_url=CONTROL)
    for call in (lambda: fb.runs.get("r1"), lambda: fb.agents.task("billing", "t1")):
        try:
            call()
        except TypeError:
            pass  # the stub reply is not a run or a task; the request is what counts
    assert [c.split("?")[0] for c in server.calls] == [
        "GET control.test/v1/runs/r1", "GET control.test/v1/agents/billing/tasks/t1",
    ]  # fmt: skip
    server = Server()
    fb = client(server, base_url=PLANE)
    with pytest.raises(ControlURLRequiredError):
        fb.runs.get("r1")
    assert server.calls == ["GET plane.internal.test/health"]


def test_the_same_address_twice_is_no_plane():
    server = Server()
    fb = client(server, base_url=CONTROL, control_url=CONTROL + "/")
    with pytest.raises(TypeError):
        fb.runs.get("r1")  # the stub reply is not a run; the request is what counts
    assert server.calls == ["GET control.test/v1/runs/r1"]


@respx.mock
def test_traces_go_to_base_url():
    # The tracer sends on its own connection, so the server is patched in rather than passed in.
    server = Server()
    respx.route().mock(side_effect=server)
    fb = Forgebench("sk_test", base_url=PLANE, control_url=CONTROL, tracing=TracingConfig())
    with fb.start_as_current_observation("step"):
        pass
    fb.close()
    assert server.calls == ["POST plane.internal.test/v1/observations/batch"]


@pytest.mark.parametrize(
    "body",
    [
        {"detail": {"code": "workspace_on_data_plane", "data_plane_origin": PLANE, "message": "Use your plane."}},
        {"error": {"code": "workspace_on_data_plane", "data_plane_origin": PLANE, "message": "Use your plane."}},
        {"detail": "Use your plane.", "code": "workspace_on_data_plane", "data_plane_origin": PLANE},
    ],
    ids=["detail", "openai", "flat"],
)
@pytest.mark.parametrize("stream", [False, True])
def test_a_refusal_names_the_plane_and_is_not_followed(body, stream):
    server = Server(reply=lambda request: httpx.Response(403, json=body))
    fb = client(server, base_url=CONTROL)
    with pytest.raises(WorkspaceOnDataPlaneError) as caught:
        result = fb.chat.completions.create(messages=[{"role": "user", "content": "hi"}], stream=stream)
        list(result)
    assert isinstance(caught.value, PermissionDeniedError)
    assert caught.value.data_plane_origin == PLANE
    assert caught.value.message == "Use your plane."
    assert server.calls == ["POST control.test/v1/chat/completions"]


def test_a_refusal_without_an_address():
    body = {"detail": {"code": "workspace_on_data_plane", "data_plane_origin": None, "message": "Use your plane."}}
    server = Server(reply=lambda request: httpx.Response(403, json=body))
    with pytest.raises(WorkspaceOnDataPlaneError) as caught:
        chat(client(server))
    assert caught.value.data_plane_origin is None


MANIFEST = {"agent_id": "a1", "etag": "e", "enforcement": "off", "skills": []}


def hook_client(server, cls=httpx.Client):
    return cls(transport=httpx.MockTransport(server))


def test_skills_hook_reads_the_manifest_from_control_url():
    server = Server(reply=lambda request: httpx.Response(200, json=MANIFEST))
    SkillsHook(api_key="sk", base_url=PLANE, control_url=CONTROL, http_client=hook_client(server)).manifest()
    assert server.calls == ["GET control.test/v1/skills/agent-manifest"]


def test_skills_hook_on_a_plane_without_control_url():
    server = Server()
    with pytest.raises(ControlURLRequiredError):
        SkillsHook(api_key="sk", base_url=PLANE, http_client=hook_client(server)).manifest()
    assert server.calls == ["GET plane.internal.test/health"]
    assert "authorization" not in server.requests[0].headers


async def test_async_skills_hook():
    server = Server(reply=lambda request: httpx.Response(200, json=MANIFEST))
    with pytest.raises(ControlURLRequiredError):
        await AsyncSkillsHook(api_key="sk", base_url=PLANE, http_client=hook_client(server, httpx.AsyncClient)).manifest()
    await AsyncSkillsHook(
        api_key="sk", base_url=PLANE, control_url=CONTROL, http_client=hook_client(server, httpx.AsyncClient)
    ).manifest()
    assert server.calls == ["GET plane.internal.test/health", "GET control.test/v1/skills/agent-manifest"]


# A control address without a base address would send model calls to the hosted default.

HOSTED = "https://api.forgebench.ai"


@pytest.mark.parametrize("make", [client, aclient], ids=["sync", "async"])
@pytest.mark.parametrize(
    "argument, env",
    [(CONTROL, None), (HOSTED, None), (None, CONTROL), (None, "http://api.forgebench.ai")],
    ids=["argument", "hosted-argument", "environment", "plain-http-environment"],
)
def test_a_control_url_without_a_base_url_is_refused_before_any_request(monkeypatch, make, argument, env):
    if env:
        monkeypatch.setenv("FORGEBENCH_CONTROL_URL", env)
    server = Server()
    with pytest.raises(BaseURLRequiredError, match="base_url .*FORGEBENCH_BASE_URL"):
        make(server, **({"control_url": argument} if argument else {}))
    assert server.requests == []


@pytest.mark.parametrize("env", [HOSTED, "https://API.forgebench.ai:443/"])
def test_the_hosted_control_url_in_the_environment_still_works_and_warns_once(monkeypatch, caplog, env):
    monkeypatch.setattr(_planes, "_warned_hosted_default", False)
    monkeypatch.setenv("FORGEBENCH_CONTROL_URL", env)
    server = Server(reply=lambda request: httpx.Response(200, json={"choices": []}))
    chat(client(server))
    client(server)
    assert server.calls == ["POST api.forgebench.ai/v1/chat/completions"]
    assert [r.levelname for r in caplog.records if "FORGEBENCH_BASE_URL" in r.getMessage()] == ["WARNING"]


def test_skills_hook_needs_no_base_url(monkeypatch):
    monkeypatch.setenv("FORGEBENCH_CONTROL_URL", CONTROL)
    SkillsHook(api_key="sk_test")
    AsyncSkillsHook(api_key="sk_test", control_url=CONTROL)
