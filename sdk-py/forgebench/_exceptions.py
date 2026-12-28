"""Typed exception hierarchy for the Forgebench SDK.

Every non-2xx response from the control plane is surfaced as a typed error so
callers can branch on, e.g., a budget trip (``BudgetExceededError`` / 402) vs an
auth failure (``AuthenticationError`` / 401) without string-matching messages.
"""

from __future__ import annotations

from typing import Any, Optional

import httpx


class ForgebenchError(Exception):
    """Base class for every error raised by the SDK."""

    #: The ``Idempotency-Key`` the failed call sent (a chat call), else None. A retry
    #: you make yourself should send it again (``extra_headers={"Idempotency-Key": key}``),
    #: so the control plane replays or refuses it instead of billing it twice.
    idempotency_key: Optional[str] = None


class ForgebenchConnectionError(ForgebenchError):
    """Network-level failure talking to the control plane (DNS, refused, timeout)."""

    def __init__(self, message: str, *, cause: Optional[BaseException] = None) -> None:
        super().__init__(message)
        self.__cause__ = cause


class StreamError(ForgebenchError):
    """A stream failed after it opened: an SSE ``event: error`` frame, or the
    stream ended without ``agent.run.completed`` / ``[DONE]`` (truncated)."""

    def __init__(self, message: str, *, code: Optional[str] = None) -> None:
        super().__init__(message)
        self.message = message
        self.code = code


class APIError(ForgebenchError):
    """Non-2xx HTTP response from the control plane.

    Mirrors the control plane's ``ErrorResponse`` shape
    (``{"detail": str, "code": str | None}``) when present.
    """

    def __init__(
        self,
        message: str,
        *,
        status_code: int,
        code: Optional[str] = None,
        body: Any = None,
        request_id: Optional[str] = None,
    ) -> None:
        super().__init__(message)
        self.message = message
        self.status_code = status_code
        self.code = code
        self.body = body
        self.request_id = request_id

    def __str__(self) -> str:  # pragma: no cover - cosmetic
        base = f"[{self.status_code}] {self.message}"
        if self.code:
            base += f" (code={self.code})"
        if self.request_id:
            base += f" (request_id={self.request_id})"
        return base


class AuthenticationError(APIError):
    """401 — missing/invalid/revoked API key or token."""


class PermissionDeniedError(APIError):
    """403 — authenticated but lacking the required role/scope."""


class WorkspaceOnDataPlaneError(PermissionDeniedError):
    """403 ``workspace_on_data_plane``: the control plane refused data for a workspace with its own data plane.

    Point ``base_url`` at :attr:`data_plane_origin`. The SDK never resends the call there itself.
    """

    @property
    def data_plane_origin(self) -> Optional[str]:
        """The data plane's address, or None if the control plane has none to give."""
        body = self.body if isinstance(self.body, dict) else {}
        for where in (body.get("detail"), body.get("error"), body):
            if isinstance(where, dict) and isinstance(where.get("data_plane_origin"), str):
                return where["data_plane_origin"]
        return None


class BaseURLRequiredError(ForgebenchError):
    """``control_url`` was given without ``base_url``, so model calls would go to the hosted default."""


class ControlURLRequiredError(ForgebenchError):
    """A control-plane method was called on a data plane without ``control_url``. The call was not sent."""


class FeatureNotOnDataPlaneError(ForgebenchError):
    """A method that a workspace with a data plane does not have: a pinned run or a one-answer agent run, and agent
    runs or tasks while its deployment does not list them. Those may need to be turned on there, and the app restarted
    afterwards. The call was not sent."""

    code = "feature_not_on_data_plane"


class NotFoundError(APIError):
    """404 — the resource does not exist (or is not visible to this tenant)."""


class BudgetExceededError(APIError):
    """402 — the pre-call budget gate fired before any provider call.

    This is the SDK surface of the governed chokepoint's budget gate: the
    tenant's monthly spend cap was reached, so the request was rejected *before*
    reaching the model gateway. No tokens were spent and nothing was metered.
    """


class TokenCapExceededError(BudgetExceededError):
    """402 ``token_cap_exceeded`` — a token cap would be exceeded by this call.

    A :class:`BudgetExceededError` subclass, so existing ``except BudgetExceededError``
    handlers keep catching it; catch this one first to tell a token cap from a spend
    cap. Raised before any provider call, so nothing was spent or metered. ``level``
    is the scope whose cap fired (``tenant`` | ``model`` | ``agent`` | ``key``) and
    ``period`` is ``monthly`` or ``daily``.
    """

    def _field(self, name: str) -> Any:
        detail = self.body.get("detail") if isinstance(self.body, dict) else None
        return detail.get(name) if isinstance(detail, dict) else None

    @property
    def level(self) -> Optional[str]:
        return self._field("level")

    @property
    def period(self) -> Optional[str]:
        return self._field("period")

    @property
    def scope_id(self) -> Optional[str]:
        """The model / agent id / key id the cap belongs to; ``None`` for the tenant cap."""
        return self._field("scope_id")

    @property
    def limit_tokens(self) -> Optional[int]:
        return self._field("limit_tokens")

    @property
    def used_tokens(self) -> Optional[int]:
        return self._field("used_tokens")

    @property
    def attempted_tokens(self) -> Optional[int]:
        return self._field("attempted_tokens")


class RateLimitError(APIError):
    """429 — too many requests."""


class ConflictError(APIError):
    """409 — conflicting state (e.g. duplicate)."""


class ValidationError(APIError):
    """422 — request body failed control-plane validation."""


class ServerError(APIError):
    """5xx — the control plane errored."""


_STATUS_TO_EXC = {
    401: AuthenticationError,
    402: BudgetExceededError,
    403: PermissionDeniedError,
    404: NotFoundError,
    409: ConflictError,
    422: ValidationError,
    429: RateLimitError,
}


def raise_for_response(response: httpx.Response) -> None:
    """Raise the most specific :class:`APIError` for a non-2xx response.

    2xx responses return without raising.
    """
    if response.is_success:
        return

    code: Optional[str] = None
    detail: Optional[str] = None
    body: Any
    try:
        body = response.json()
        if isinstance(body, dict):
            # Two response shapes reach this code:
            #   generic ErrorResponse:  {"detail": str, "code": str | None}
            #   structured error body:  {"detail": {"message": ..., "code": ...}}
            # (FastAPI's HTTPException always nests the raise's `detail=` payload
            # under a top-level "detail" key — a dict passed to `detail=` is never
            # hoisted to the top level, so `code` must be read from wherever the
            # raiser actually put it: top-level for the generic shape, nested for
            # the structured one.)
            raw_detail = body.get("detail")
            if raw_detail is None and body.get("error") is not None:
                # OpenAI-style envelope on the compatible routes:
                # {"error": {"code": ..., "message": ...}} or {"error": "code"}.
                raw_detail = body["error"]
                if isinstance(raw_detail, str):
                    raw_detail = {"code": raw_detail, "message": raw_detail}
            if isinstance(raw_detail, dict):
                detail = str(raw_detail.get("message") or raw_detail)
                # model_not_allowed et al. arrive as ``code`` or ``error``.
                c = raw_detail.get("code") or raw_detail.get("error")
            else:
                detail = str(raw_detail) if raw_detail is not None else None
                c = body.get("code")
            code = str(c) if c is not None else None
    except ValueError:
        body = response.text or None
        detail = body if isinstance(body, str) else None

    message = detail or response.reason_phrase or f"HTTP {response.status_code}"
    request_id = response.headers.get("x-request-id")

    status = response.status_code
    exc_cls = _STATUS_TO_EXC.get(status)
    if status == 402 and code == "token_cap_exceeded":
        exc_cls = TokenCapExceededError
    if status == 403 and code == "workspace_on_data_plane":
        exc_cls = WorkspaceOnDataPlaneError
    if exc_cls is None:
        exc_cls = ServerError if status >= 500 else APIError

    raise exc_cls(
        message,
        status_code=status,
        code=code,
        body=body,
        request_id=request_id,
    )
