"""An app with a data plane has two addresses (FB-2193): base_url (the plane) and control_url."""

import httpx
import pytest
import respx

from forgebench import (
    APIError,
    AsyncForgebench,
    AsyncSkillsHook,
    BaseURLRequiredError,
    ConflictError,
    ControlURLRequiredError,
    FeatureNotOnDataPlaneError,
    Forgebench,
    ForgebenchError,
    NotFoundError,
    PermissionDeniedError,
    ServerError,
    SkillsHook,
    TaskReply,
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
    # A read asks the address first: a plane that lists the feature would be asked for the run or task itself.
    assert [c.split("?")[0] for c in server.calls] == [
        "GET plane.internal.test/health", "GET control.test/v1/runs/r1", "GET control.test/v1/agents/billing/tasks/t1",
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


# Agent tasks on a data plane (FB-2252): sent to a plane only when its /health lists ``agent_tasks``.

TASK = {
    "id": "t1", "context_id": "c1", "status": {"state": "working"},
    "input": {"message": {"role": "user", "parts": [{"text": "go"}]}},
    "delivery": "pull", "created_at": "2026-12-23T00:00:00Z", "updated_at": "2026-12-23T00:00:00Z",
}


def plane_health(features):
    def health(request):
        body = {"status": "ok", "own_data_plane": True}
        if features is not None:
            body["features"] = features
        return httpx.Response(200, json=body)

    return health


def tasks_server(reply=None, features=("agent_tasks",)):
    return Server(reply=reply or (lambda request: httpx.Response(200, json=TASK)), health=plane_health(list(features)))


def task_calls(fb):
    return (
        lambda: fb.agents.call("billing", text="a prompt"),
        lambda: fb.agents.task("billing", "t1"),
        lambda: fb.agents.cancel("billing", "t1"),
        lambda: fb.agents.next_task(),
        lambda: fb.agents.reply("t1", TaskReply("completed")),
    )


PLANE_TASK_CALLS = [
    "GET plane.internal.test/health",
    "POST plane.internal.test/v1/agents/billing/tasks",
    "GET plane.internal.test/v1/agents/billing/tasks/t1",
    "POST plane.internal.test/v1/agents/billing/tasks/t1/cancel",
    "GET plane.internal.test/v1/agents/me/tasks/next",
    "POST plane.internal.test/v1/agents/me/tasks/t1/result",
]


@pytest.mark.parametrize("kwargs", [{"control_url": CONTROL}, {}], ids=["with_control_url", "without"])
def test_agent_tasks_go_to_a_plane_that_lists_them(kwargs):
    server = tasks_server()
    fb = client(server, base_url=PLANE, **kwargs)
    for call in task_calls(fb):
        call()
    # One keyless question for the whole client, and nothing to the control plane.
    assert server.calls == PLANE_TASK_CALLS
    assert "authorization" not in server.requests[0].headers


async def test_agent_tasks_go_to_a_plane_that_lists_them_async():
    server = tasks_server()
    fb = aclient(server, base_url=PLANE, control_url=CONTROL)
    for call in task_calls(fb):
        await call()
    assert server.calls == PLANE_TASK_CALLS


@pytest.mark.parametrize("features", [None, [], ["agent_runs"], "agent_tasks"], ids=["absent", "empty", "other", "text"])
def test_a_plane_that_does_not_list_tasks_is_sent_none(features):
    server = Server(health=plane_health(features))
    fb = client(server, base_url=PLANE, control_url=CONTROL)
    for call in (
        lambda: fb.agents.call("billing", text="a prompt"),
        lambda: fb.agents.cancel("billing", "t1"),
        lambda: fb.agents.next_task(),
        lambda: fb.agents.reply("t1", TaskReply("completed")),
        lambda: fb.agents.serve(lambda task: "ok", max_tasks=1),
    ):
        with pytest.raises(FeatureNotOnDataPlaneError, match="turned on .* restarted"):
            call()
    assert server.calls == ["GET plane.internal.test/health"]


def test_runs_stay_refused_on_a_plane_that_lists_tasks():
    server = tasks_server()
    fb = client(server, base_url=PLANE, control_url=CONTROL)
    for call, can_be_turned_on in (
        (lambda: fb.runs.create(input={"secret": 1}), True),
        (lambda: fb.agents.run("a1", message="a prompt"), False),
    ):
        with pytest.raises(FeatureNotOnDataPlaneError) as caught:
            call()
        assert ("turned on" in str(caught.value)) is can_be_turned_on
    assert server.calls == ["GET plane.internal.test/health"]


def test_features_of_an_address_that_is_no_plane_change_nothing():
    server = Server(
        reply=lambda request: httpx.Response(200, json=TASK),
        health=lambda request: httpx.Response(200, json={"own_data_plane": False, "features": ["agent_tasks"]}),
    )
    fb = client(server, base_url="https://self-hosted.test", control_url=CONTROL)
    fb.agents.call("billing", text="hi")
    fb.agents.task("billing", "t1")
    assert server.calls == [
        "GET self-hosted.test/health",
        "POST self-hosted.test/v1/agents/billing/tasks",
        "GET control.test/v1/agents/billing/tasks/t1",
    ]


@pytest.mark.parametrize("base_url", [None, "http://localhost:8000"], ids=["hosted", "http"])
def test_tasks_without_a_plane_send_what_they_sent_before(base_url):
    server = Server(reply=lambda request: httpx.Response(200, json=TASK))
    fb = client(server, base_url=base_url)
    for call in task_calls(fb):
        call()
    host = "localhost" if base_url else "api.forgebench.ai"
    assert server.calls == [c.replace("plane.internal.test", host) for c in PLANE_TASK_CALLS[1:]]


NOT_HELD = [
    httpx.Response(404, json={"detail": "task not found"}),
    httpx.Response(403, json={"detail": {"code": "feature_not_on_data_plane", "message": "Not turned on."}}),
]


def not_on_the_plane(answer):
    def reply(request):
        if request.url.host == "plane.internal.test":
            return httpx.Response(answer.status_code, content=answer.content)
        return httpx.Response(200, json={**TASK, "status": {"state": "completed"}})

    return reply


HELD_READ = [
    "GET plane.internal.test/health",
    "GET plane.internal.test/v1/agents/billing/tasks/t1",
    "GET control.test/v1/agents/billing/tasks/t1",
]


@pytest.mark.parametrize("answer", NOT_HELD, ids=["not_found", "not_turned_on"])
def test_a_task_the_plane_does_not_hold_is_read_from_control(answer):
    server = tasks_server(reply=not_on_the_plane(answer))
    fb = client(server, base_url=PLANE, control_url=CONTROL)
    assert fb.agents.task("billing", "t1", wait=5).state == "completed"
    assert server.calls == HELD_READ
    assert [r.url.params["wait"] for r in server.requests[1:]] == ["5", "5"]


async def test_a_task_the_plane_does_not_hold_is_read_from_control_async():
    server = tasks_server(reply=not_on_the_plane(NOT_HELD[0]))
    fb = aclient(server, base_url=PLANE, control_url=CONTROL)
    assert (await fb.agents.task("billing", "t1")).state == "completed"
    assert server.calls == HELD_READ


@pytest.mark.parametrize(
    "status, code", [(401, None), (403, "not_permitted"), (500, None)], ids=["auth", "forbidden", "broken"]
)
def test_another_refused_task_read_is_not_resent_to_control(status, code):
    body = {"detail": {"code": code, "message": "no"}} if code else {"detail": "no"}
    server = tasks_server(reply=lambda request: httpx.Response(status, json=body))
    fb = client(server, base_url=PLANE, control_url=CONTROL, max_retries=0)
    with pytest.raises(APIError) as caught:
        fb.agents.task("billing", "t1")
    assert caught.value.status_code == status
    assert server.calls == HELD_READ[:2]


def test_a_missing_task_without_control_url_is_not_found():
    server = tasks_server(reply=lambda request: httpx.Response(404, json={"detail": "task not found"}))
    fb = client(server, base_url=PLANE)
    with pytest.raises(NotFoundError):
        fb.agents.task("billing", "t1")
    assert server.calls == HELD_READ[:2]


@pytest.mark.parametrize("status", [403, 404])
def test_a_refused_new_task_is_never_resent_to_control(status):
    body = {"detail": {"code": "feature_not_on_data_plane", "message": "Not turned on."}}
    server = tasks_server(reply=lambda request: httpx.Response(status, json=body))
    fb = client(server, base_url=PLANE, control_url=CONTROL)
    for call in (lambda: fb.agents.call("billing", text="a prompt"), lambda: fb.agents.cancel("billing", "t1")):
        with pytest.raises(APIError):
            call()
    assert server.calls == [PLANE_TASK_CALLS[0], PLANE_TASK_CALLS[1], PLANE_TASK_CALLS[3]]


@pytest.mark.parametrize(
    "status, code, error",
    [
        (403, "agent_tasks_stopped", PermissionDeniedError),
        (503, "agent_tasks_recovering", ServerError),
        (409, "agent_task_storage_full", ConflictError),
        (409, "push_delivery_not_on_data_plane", ConflictError),
    ],
)
def test_a_plane_refusal_of_a_new_task_reaches_the_caller_and_is_sent_once(status, code, error):
    refusal = httpx.Response(status, json={"detail": {"code": code, "message": "no"}}, headers={"retry-after": "60"})
    server = tasks_server(reply=lambda request: refusal)
    fb = client(server, base_url=PLANE, control_url=CONTROL)  # the default retries
    with pytest.raises(error) as caught:
        fb.agents.call("billing", text="hi")
    assert caught.value.code == code
    assert server.calls == PLANE_TASK_CALLS[:2]


CLAIM = ["GET plane.internal.test/health", "GET plane.internal.test/v1/agents/me/tasks/next"]
NOT_TURNED_ON = {"detail": {"code": "feature_not_on_data_plane", "message": "Not turned on."}}


def test_a_worker_stops_on_a_refused_claim():
    server = tasks_server(reply=lambda request: httpx.Response(403, json=NOT_TURNED_ON))
    fb = client(server, base_url=PLANE)
    with pytest.raises(PermissionDeniedError) as caught:
        fb.agents.serve(lambda task: "ok", max_tasks=3)
    assert caught.value.code == "feature_not_on_data_plane"
    assert server.calls == CLAIM


async def test_a_worker_stops_on_a_refused_claim_async():
    server = tasks_server(reply=lambda request: httpx.Response(403, json=NOT_TURNED_ON))
    fb = aclient(server, base_url=PLANE)
    with pytest.raises(PermissionDeniedError):
        await fb.agents.serve(lambda task: "ok", max_tasks=3)
    assert server.calls == CLAIM


def test_a_failed_check_sends_tasks_to_base_url_and_asks_again():
    answers = [httpx.Response(503), httpx.Response(503)]
    lists_tasks = plane_health(["agent_tasks"])
    server = Server(
        reply=lambda request: httpx.Response(200, json=TASK),
        health=lambda request: answers.pop(0) if answers else lists_tasks(request),
    )
    fb = client(server, base_url=PLANE, control_url=CONTROL)
    fb.agents.call("billing", text="hi")
    fb.agents.task("billing", "t1")
    fb.agents.task("billing", "t1")
    assert server.calls == [
        "GET plane.internal.test/health",
        "POST plane.internal.test/v1/agents/billing/tasks",
        "GET plane.internal.test/health",
        "GET plane.internal.test/v1/agents/billing/tasks/t1",
        "GET plane.internal.test/health",
        "GET plane.internal.test/v1/agents/billing/tasks/t1",
    ]


UNCHECKED_READ = [HELD_READ[0], HELD_READ[1]]


@pytest.mark.parametrize("status", [429, 503])
def test_while_the_check_fails_a_task_the_plane_holds_is_read_there_only(status):
    def reply(request):
        if request.url.host == "control.test":
            return httpx.Response(404, json={"detail": "task not found"})
        return httpx.Response(200, json=TASK)

    server = Server(reply=reply, health=lambda request: httpx.Response(status))
    fb = client(server, base_url=PLANE, control_url=CONTROL)
    assert fb.agents.task("billing", "t1").id == "t1"
    assert server.calls == UNCHECKED_READ


@pytest.mark.parametrize("answer", NOT_HELD, ids=["not_found", "not_turned_on"])
def test_while_the_check_fails_a_task_the_plane_does_not_hold_is_read_from_control(answer):
    server = Server(reply=not_on_the_plane(answer), health=lambda request: httpx.Response(503))
    fb = client(server, base_url=PLANE, control_url=CONTROL)
    assert fb.agents.task("billing", "t1").state == "completed"
    assert server.calls == HELD_READ


def control_fails(how, plane_answer):
    def reply(request):
        if request.url.host == "plane.internal.test":
            return httpx.Response(plane_answer.status_code, content=plane_answer.content)
        if how == "unreachable":
            raise httpx.ConnectTimeout("no route", request=request)
        return httpx.Response(how, json={"detail": "control's words"})

    return reply


@pytest.mark.parametrize("how", ["unreachable", 401, 404, 500])
@pytest.mark.parametrize("answer, error", list(zip(NOT_HELD, [NotFoundError, PermissionDeniedError])), ids=["404", "403"])
def test_the_plane_answers_when_the_control_plane_has_no_copy(answer, error, how):
    server = tasks_server(reply=control_fails(how, answer))
    fb = client(server, base_url=PLANE, control_url=CONTROL, max_retries=0)
    with pytest.raises(error) as caught:
        fb.agents.task("billing", "t1")
    assert caught.value.message in ("task not found", "Not turned on.")
    assert server.calls == HELD_READ


async def test_the_plane_answers_when_the_control_plane_has_no_copy_async():
    server = tasks_server(reply=control_fails("unreachable", NOT_HELD[0]))
    fb = aclient(server, base_url=PLANE, control_url=CONTROL, max_retries=0)
    with pytest.raises(NotFoundError):
        await fb.agents.task("billing", "t1")
    assert server.calls == HELD_READ


@pytest.mark.parametrize("plane", [True, False], ids=["plane_without_tasks", "no_plane"])
def test_a_task_read_sent_to_control_is_not_sent_twice(plane):
    server = Server(
        reply=lambda request: httpx.Response(404, json={"detail": "task not found"}),
        health=lambda request: httpx.Response(200, json={"own_data_plane": plane}),
    )
    fb = client(server, base_url=PLANE, control_url=CONTROL)
    with pytest.raises(NotFoundError):
        fb.agents.task("billing", "t1")
    assert server.calls == [HELD_READ[0], HELD_READ[2]]


@pytest.mark.parametrize("own_data_plane", [True, False], ids=["plane_without_tasks", "no_plane"])
def test_a_check_that_answers_while_a_read_is_out_does_not_lose_the_task(own_data_plane):
    """The first check fails, so the read goes to base_url; a second call's check succeeds before the answer is in."""
    answers = [httpx.Response(503)]

    def health(request):
        return answers.pop(0) if answers else httpx.Response(200, json={"own_data_plane": own_data_plane})

    def reply(request):
        if request.url.host == "control.test":
            return httpx.Response(200, json=TASK)
        fb.agents.task("billing", "t2")
        return httpx.Response(403, json=NOT_TURNED_ON)

    server = Server(reply=reply, health=health)
    fb = client(server, base_url=PLANE, control_url=CONTROL)
    assert fb.agents.task("billing", "t1").id == "t1"
    assert server.calls == [
        HELD_READ[0],
        HELD_READ[1],
        HELD_READ[0],
        "GET control.test/v1/agents/billing/tasks/t2",
        HELD_READ[2],
    ]


@pytest.mark.parametrize("path", ["/v1/agents/billing/tasks", "/v1/agents/billing/tasks/t1", "/v1/runs", "/v1/runs/r1"])
def test_an_answer_arriving_while_an_address_is_picked_is_not_half_read(path):
    """Another thread's first check finishes between two reads of this call."""
    answer = httpx.Response(200, json={"own_data_plane": True, "features": ["agent_tasks", "agent_runs"]})

    class Racing(_planes.Addresses):
        raced = False

        def __getattribute__(self, name):
            value = super().__getattribute__(name)
            if name in ("plane", "agent_tasks", "agent_runs") and not self.raced:
                self.raced = True
                self.learn(answer)
            return value

    addresses = Racing(PLANE, CONTROL)
    assert addresses.url(path) in (None, PLANE + path)  # None: ask, as before the answer
    assert addresses.raced
    assert addresses.url(path) == PLANE + path


# Agent runs on a data plane (FB-2267): sent to a plane only when its /health lists ``agent_runs``.

RUN = {"id": "r1", "status": "succeeded", "model": "m"}


def runs_server(reply=None):
    return Server(reply=reply or (lambda request: httpx.Response(200, json=RUN)), health=plane_health(["agent_runs"]))


def run_calls(fb):
    return (
        lambda: fb.runs.create(input={"secret": 1}),
        lambda: fb.runs.get("r1"),
        lambda: fb.runs.wait("r1"),
        lambda: fb.agents.run("a1", input={"secret": 1}),
    )


PLANE_RUN_CALLS = [
    "GET plane.internal.test/health",
    "POST plane.internal.test/v1/runs",
    "GET plane.internal.test/v1/runs/r1",
    "GET plane.internal.test/v1/runs/r1",
    "POST plane.internal.test/v1/runs",
]


@pytest.mark.parametrize("kwargs", [{"control_url": CONTROL}, {}], ids=["with_control_url", "without"])
def test_agent_runs_go_to_a_plane_that_lists_them(kwargs):
    server = runs_server()
    fb = client(server, base_url=PLANE, **kwargs)
    for call in run_calls(fb):
        call()
    # One keyless question for the whole client, and no run to the control plane.
    assert server.calls == PLANE_RUN_CALLS
    assert "authorization" not in server.requests[0].headers


async def test_agent_runs_go_to_a_plane_that_lists_them_async():
    server = runs_server()
    fb = aclient(server, base_url=PLANE, control_url=CONTROL)
    for call in run_calls(fb):
        await call()
    assert server.calls == PLANE_RUN_CALLS


def test_a_pinned_run_and_a_one_answer_run_stay_refused_on_a_plane_that_lists_runs():
    server = runs_server()
    fb = client(server, base_url=PLANE, control_url=CONTROL)
    for call in (
        lambda: fb.runs.create(deployment_id="d1", deployment_version_id="v1", input={"secret": 1}),
        lambda: fb.agents.run("a1", message="a prompt"),
        lambda: next(fb.agents.run("a1", message="a prompt", stream=True)),
        lambda: fb.agents.call("billing", text="a prompt"),
    ):
        with pytest.raises(FeatureNotOnDataPlaneError):
            call()
    assert server.calls == ["GET plane.internal.test/health"]


@pytest.mark.parametrize(
    "features", [None, [], ["agent_tasks"], "agent_runs"], ids=["absent", "empty", "other", "text"]
)
def test_a_plane_that_does_not_list_runs_is_sent_none(features):
    server = Server(health=plane_health(features))
    fb = client(server, base_url=PLANE, control_url=CONTROL)
    for call in (lambda: fb.runs.create(input={"secret": 1}), lambda: fb.agents.run("a1", input={"secret": 1})):
        with pytest.raises(FeatureNotOnDataPlaneError, match="turned on .* restarted"):
            call()
    assert server.calls == ["GET plane.internal.test/health"]


async def test_a_plane_that_does_not_list_runs_is_sent_none_async():
    server = Server(health=plane_health([]))
    fb = aclient(server, base_url=PLANE, control_url=CONTROL)
    for call in (lambda: fb.runs.create(input={"secret": 1}), lambda: fb.agents.run("a1", input={"secret": 1})):
        with pytest.raises(FeatureNotOnDataPlaneError):
            await call()
    assert server.calls == ["GET plane.internal.test/health"]


# What a run may already have done when the answer is lost or bad: none of these sends it again.
LOST = [httpx.ReadTimeout, httpx.WriteTimeout, httpx.ReadError, httpx.RemoteProtocolError, 408, 425, 500, 502, 503, 504]


def fails_with(failure):
    def reply(request):
        if isinstance(failure, int):
            return httpx.Response(failure, json={"detail": "no"}, headers={"retry-after": "0"})
        raise failure("lost", request=request)

    return reply


@pytest.mark.parametrize("failure", LOST, ids=lambda f: getattr(f, "__name__", str(f)))
def test_a_run_is_never_resent(failure):
    for call in (lambda fb: fb.runs.create(input={"q": 1}), lambda fb: fb.agents.run("a1", input={"q": 1})):
        server = runs_server(reply=fails_with(failure))
        fb = client(server, base_url=PLANE, control_url=CONTROL, max_retries=2)
        with pytest.raises(ForgebenchError):
            call(fb)
        assert server.calls == PLANE_RUN_CALLS[:2]


@pytest.mark.parametrize("failure", LOST, ids=lambda f: getattr(f, "__name__", str(f)))
async def test_a_run_is_never_resent_async(failure):
    for call in (lambda fb: fb.runs.create(input={"q": 1}), lambda fb: fb.agents.run("a1", input={"q": 1})):
        server = runs_server(reply=fails_with(failure))
        fb = aclient(server, base_url=PLANE, control_url=CONTROL, max_retries=2)
        with pytest.raises(ForgebenchError):
            await call(fb)
        assert server.calls == PLANE_RUN_CALLS[:2]


RUN_NOT_HELD = [
    httpx.Response(404, json={"detail": "run not found"}),
    httpx.Response(403, json={"detail": {"code": "feature_not_on_data_plane", "message": "Not turned on."}}),
]
HELD_RUN_READ = [
    "GET plane.internal.test/health",
    "GET plane.internal.test/v1/runs/r1",
    "GET control.test/v1/runs/r1",
]


def run_not_on_the_plane(answer):
    def reply(request):
        if request.url.host == "plane.internal.test":
            return httpx.Response(answer.status_code, content=answer.content)
        return httpx.Response(200, json=RUN)

    return reply


@pytest.mark.parametrize("answer", RUN_NOT_HELD, ids=["not_found", "not_turned_on"])
def test_a_run_the_plane_does_not_hold_is_read_from_control(answer):
    server = runs_server(reply=run_not_on_the_plane(answer))
    fb = client(server, base_url=PLANE, control_url=CONTROL)
    assert fb.runs.get("r1").status == "succeeded"
    assert server.calls == HELD_RUN_READ


async def test_a_run_the_plane_does_not_hold_is_read_from_control_async():
    server = runs_server(reply=run_not_on_the_plane(RUN_NOT_HELD[0]))
    fb = aclient(server, base_url=PLANE, control_url=CONTROL)
    assert (await fb.runs.wait("r1")).status == "succeeded"
    assert server.calls == HELD_RUN_READ


@pytest.mark.parametrize("status", [401, 403, 500], ids=["auth", "not_permitted", "broken"])
def test_another_refused_run_read_is_not_resent_to_control(status):
    server = runs_server(reply=lambda request: httpx.Response(status, json={"detail": "not permitted to read this run"}))
    fb = client(server, base_url=PLANE, control_url=CONTROL, max_retries=0)
    with pytest.raises(APIError) as caught:
        fb.runs.get("r1")
    assert caught.value.status_code == status
    assert server.calls == HELD_RUN_READ[:2]


@pytest.mark.parametrize("status", [429, 503])
def test_while_the_check_fails_a_run_is_read_from_the_address_it_was_sent_to(status):
    server = Server(reply=lambda request: httpx.Response(200, json=RUN), health=lambda request: httpx.Response(status))
    fb = client(server, base_url=PLANE, control_url=CONTROL)
    fb.runs.create(input={"secret": 1})
    fb.runs.get("r1")
    assert server.calls == [
        "GET plane.internal.test/health",
        "POST plane.internal.test/v1/runs",
        "GET plane.internal.test/health",
        "GET plane.internal.test/v1/runs/r1",
    ]


def test_features_of_an_address_that_is_no_plane_change_nothing_for_runs():
    server = Server(
        reply=lambda request: httpx.Response(200, json=RUN),
        health=lambda request: httpx.Response(200, json={"own_data_plane": False, "features": ["agent_runs"]}),
    )
    fb = client(server, base_url="https://self-hosted.test", control_url=CONTROL)
    fb.runs.create(input={"q": 1})
    fb.runs.get("r1")
    assert server.calls == [
        "GET self-hosted.test/health",
        "POST self-hosted.test/v1/runs",
        "GET control.test/v1/runs/r1",
    ]


@pytest.mark.parametrize("base_url", [None, "http://localhost:8000"], ids=["hosted", "http"])
def test_runs_without_a_plane_send_what_they_sent_before(base_url):
    server = Server(reply=lambda request: httpx.Response(200, json=RUN))
    fb = client(server, base_url=base_url)
    for call in run_calls(fb):
        call()
    host = "localhost" if base_url else "api.forgebench.ai"
    assert server.calls == [c.replace("plane.internal.test", host) for c in PLANE_RUN_CALLS[1:]]


@pytest.mark.parametrize("own_data_plane", [True, False], ids=["plane_without_runs", "no_plane"])
@pytest.mark.parametrize("answer", RUN_NOT_HELD, ids=["not_found", "not_turned_on"])
def test_a_check_that_answers_while_a_run_read_is_out_does_not_lose_the_run(own_data_plane, answer):
    """The first check fails, so the read goes to base_url; a second call's check succeeds before the answer is in."""
    answers = [httpx.Response(503)]

    def health(request):
        return answers.pop(0) if answers else httpx.Response(200, json={"own_data_plane": own_data_plane})

    def reply(request):
        if request.url.host == "control.test":
            return httpx.Response(200, json=RUN)
        fb.runs.get("r2")
        return httpx.Response(answer.status_code, content=answer.content)

    server = Server(reply=reply, health=health)
    fb = client(server, base_url=PLANE, control_url=CONTROL)
    assert fb.runs.get("r1").id == "r1"
    assert server.calls == [
        HELD_RUN_READ[0],
        HELD_RUN_READ[1],
        HELD_RUN_READ[0],
        "GET control.test/v1/runs/r2",
        HELD_RUN_READ[2],
    ]


async def test_a_check_that_answers_while_a_run_read_is_out_does_not_lose_the_run_async():
    answers = [httpx.Response(503)]

    def health(request):
        return answers.pop(0) if answers else httpx.Response(200, json={"own_data_plane": True})

    async def reply(request):
        if request.url.host == "control.test":
            return httpx.Response(200, json=RUN)
        await fb.runs.get("r2")
        return httpx.Response(404, json={"detail": "run not found"})

    server = Server(reply=reply, health=health)
    fb = aclient(server, base_url=PLANE, control_url=CONTROL)
    assert (await fb.runs.get("r1")).id == "r1"
    assert server.calls[-1] == HELD_RUN_READ[2]


# A /health that is not answered with 200 and a JSON object says nothing about the address.

NO_ANSWER = [(204, ""), (301, ""), (401, ""), (403, ""), (404, ""), (200, "<html>Sign in</html>"), (200, "[]")]
NO_ANSWER_IDS = ["204", "301", "401", "403", "404", "login_page", "not_an_object"]


@pytest.mark.parametrize("status, text", NO_ANSWER, ids=NO_ANSWER_IDS)
def test_a_plane_whose_health_is_refused_is_still_sent_its_runs_and_tasks(status, text):
    server = Server(
        reply=lambda request: httpx.Response(200, json=TASK if "/tasks/" in request.url.path else RUN),
        health=lambda request: httpx.Response(status, text=text),
    )
    fb = client(server, base_url=PLANE, control_url=CONTROL)
    fb.runs.create(input={"secret": 1})
    fb.runs.get("r1")
    fb.runs.get("r1")
    fb.agents.task("billing", "t1")
    # Asked once: not again until the wait is over.
    assert server.calls == [
        "GET plane.internal.test/health",
        "POST plane.internal.test/v1/runs",
        "GET plane.internal.test/v1/runs/r1",
        "GET plane.internal.test/v1/runs/r1",
        "GET plane.internal.test/v1/agents/billing/tasks/t1",
    ]


def test_an_address_whose_health_is_never_found_keeps_working():
    def reply(request):
        if request.url.host == "self-hosted.test" and request.url.path == "/v1/runs/r1":
            return httpx.Response(404, json={"detail": "Not Found"})
        return httpx.Response(200, json=RUN)

    server = Server(reply=reply, health=lambda request: httpx.Response(404))
    fb = client(server, base_url="https://self-hosted.test", control_url=CONTROL)
    assert fb.runs.get("r1").id == "r1"
    fb.environments.list()
    assert server.calls == [
        "GET self-hosted.test/health",
        "GET self-hosted.test/v1/runs/r1",
        "GET control.test/v1/runs/r1",
        "GET control.test/v1/environments",
    ]
    server = Server(health=lambda request: httpx.Response(404))
    fb = client(server, base_url="https://self-hosted.test")
    fb.environments.list()
    fb.environments.list()
    assert server.calls == ["GET self-hosted.test/health"] + ["GET self-hosted.test/v1/environments"] * 2


@pytest.mark.parametrize("status, text", [(404, ""), (200, "<html>Sign in</html>")], ids=["404", "login_page"])
def test_a_refused_health_is_asked_again_after_the_wait(monkeypatch, status, text):
    monkeypatch.setattr(_planes, "ASK_AGAIN_S", 0.0)
    answers = [httpx.Response(status, text=text)]
    lists_runs = plane_health(["agent_runs"])
    server = Server(
        reply=lambda request: httpx.Response(200, json=RUN),
        health=lambda request: answers.pop(0) if answers else lists_runs(request),
    )
    fb = client(server, base_url=PLANE, control_url=CONTROL)
    for _ in range(3):
        fb.runs.get("r1")
    assert server.calls == [
        "GET plane.internal.test/health",
        "GET plane.internal.test/v1/runs/r1",
        "GET plane.internal.test/health",
        "GET plane.internal.test/v1/runs/r1",
        "GET plane.internal.test/v1/runs/r1",
    ]
