import pytest
from forgebench.frameworks import AgentConnection


def connection(**kwargs):
    return AgentConnection(
        **(
            {
                "api_key": "sk-test-secret",
                "base_url": "http://localhost:8000",
                "session_id": "conversation-1",
                "trace_id": "run-1",
            }
            | kwargs
        )
    )


@pytest.mark.parametrize("suffix", ["", "/", "/v1", "/v1/"])
def test_endpoint_and_correlation(suffix):
    c = connection(base_url="https://gateway.example" + suffix)
    assert c.openai_options() == {
        "api_key": "sk-test-secret",
        "base_url": "https://gateway.example/v1",
        "default_headers": {"X-Forgebench-Session": "conversation-1"},
        "extra_body": {"session_id": "conversation-1", "trace_id": "run-1"},
        "max_retries": 0,
    }
    assert "sk-test-secret" not in repr(c)


@pytest.mark.parametrize(
    "kwargs",
    [
        {"session_id": ""},
        {"trace_id": "\nheader"},
        {"trace_id": "has space"},
        {"trace_id": "a" * 65},
        {"session_id": "a" * 129},
        {"api_key": ""},
        {"agent_version": ""},
        {"agent_version": " release"},
        {"agent_version": "invalid\r\nvalue"},
        {"agent_version": "vé"},
        {"agent_version": "a" * 65},
        {"base_url": "https://user:secret@host"},
        {"base_url": "https://host?key=secret"},
        {"base_url": "file:///tmp"},
    ],
)
def test_invalid_connection_rejected(kwargs):
    with pytest.raises(ValueError):
        connection(**kwargs)


def test_connections_do_not_share_mutable_headers():
    a, b = connection(), connection(api_key="sk-other")
    a.openai_options()["default_headers"]["X-Forgebench-Session"] = "changed"
    assert (
        b.openai_options()["default_headers"]["X-Forgebench-Session"]
        == "conversation-1"
    )


@pytest.mark.parametrize("version", ["2026.11.28", "a" * 64])
def test_release_label_is_scoped_to_each_agent_connection(version):
    released = connection(agent_version=version)
    assert released.openai_options()["default_headers"]["X-Agent-Version"] == version
    assert "X-Agent-Version" not in connection().openai_options()["default_headers"]
