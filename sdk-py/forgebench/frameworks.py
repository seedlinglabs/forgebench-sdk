"""Per-agent connections for Python frameworks. No global environment mutation."""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Optional
from urllib.parse import urlsplit, urlunsplit

from ._trace import MAX_SESSION_LENGTH, MAX_TRACE_ID_LENGTH, SESSION_HEADER


@dataclass(frozen=True)
class AgentConnection:
    """One agent credential and one conversation/run, shared by its model calls.

    Create a separate connection per agent and per run. The key, rather than a
    caller-supplied agent name, determines attribution at the gateway.
    """

    api_key: str = field(repr=False)
    base_url: str
    session_id: str
    trace_id: str
    agent_version: Optional[str] = None

    def __post_init__(self):
        for name, limit in (
            ("session_id", MAX_SESSION_LENGTH),
            ("trace_id", MAX_TRACE_ID_LENGTH),
        ):
            value = getattr(self, name)
            if (
                not value.strip()
                or len(value) > limit
                or any(
                    ord(c) < (33 if name == "trace_id" else 32) or ord(c) > 126
                    for c in value
                )
            ):
                raise ValueError(
                    f"{name} must contain 1-{limit} printable ASCII characters"
                )
        version = self.agent_version
        if version is not None and (
            not isinstance(version, str)
            or not 1 <= len(version) <= 64
            or not version.isascii()
            or not version.isprintable()
            or version != version.strip()
        ):
            raise ValueError(
                "agent_version must be 1-64 printable ASCII characters without surrounding whitespace"
            )
        if not self.api_key.strip():
            raise ValueError("An agent API key is required")
        url = urlsplit(self.base_url)
        if (
            url.scheme not in ("http", "https")
            or not url.hostname
            or url.username
            or url.password
            or url.query
            or url.fragment
        ):
            raise ValueError(
                "base_url must be an HTTP(S) URL without credentials, query or fragment"
            )
        path = url.path.rstrip("/")
        if not path.endswith("/v1"):
            path += "/v1"
        object.__setattr__(
            self, "base_url", urlunsplit((url.scheme, url.netloc, path, "", ""))
        )

    def openai_options(self) -> dict:
        """Options for an OpenAI-compatible client, including run correlation."""
        headers = {SESSION_HEADER: self.session_id}
        if self.agent_version is not None:
            headers["X-Agent-Version"] = self.agent_version
        return {
            "api_key": self.api_key,
            "base_url": self.base_url,
            "default_headers": headers,
            "extra_body": {"session_id": self.session_id, "trace_id": self.trace_id},
            "max_retries": 0,
        }

    def langgraph_model(self, model: str):
        """Return ChatOpenAI for use in a LangGraph node (optional dependency)."""
        from langchain_openai import ChatOpenAI

        return ChatOpenAI(model=model, **self.openai_options())

    def crewai_model(self, model: str):
        """Return CrewAI's LiteLLM model with per-agent headers and no retries.

        The explicit LiteLLM path preserves extra_headers; CrewAI's native
        provider path need not forward that option. Install crewai[litellm].
        """
        from crewai import LLM

        options = self.openai_options()
        return LLM(
            model="openai/" + model,
            is_litellm=True,
            api_key=options["api_key"],
            base_url=options["base_url"],
            extra_headers=options["default_headers"],
            extra_body=options["extra_body"],
            num_retries=0,
        )
