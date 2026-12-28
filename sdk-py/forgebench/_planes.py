"""Which of an app's two addresses a request goes to (FB-2193).

``base_url`` is where the app talks: the data plane, for a workspace that has one. ``control_url`` is the control
plane, for the methods only it serves. The patterns mirror the server's route list
(packages/route-contract/routes.json); tests check every method against it.

The SDK asks ``base_url`` whether it is a data plane (``GET /health``, no key) only when the answer changes what
happens: before a control-plane, runs or task method, never for a model call. It asks only an address that can be a
plane: a plane's address is https (the control plane accepts no other, bar loopback in development), and the hosted
address is not one.

The same answer lists the plane's features. A plane that lists ``agent_tasks`` is sent tasks, and one that lists
``agent_runs`` is sent runs; any other is not.
"""

from __future__ import annotations

import logging
import os
import re
import time
from typing import Optional
from urllib.parse import urlsplit

import httpx

from ._exceptions import BaseURLRequiredError, ControlURLRequiredError, FeatureNotOnDataPlaneError

HOSTED_HOST = "api.forgebench.ai"
#: How long after a refused or unreadable answer (no 429, no 5xx, no 200 with a JSON object) it is asked again.
ASK_AGAIN_S = 60.0
_HOSTED_URL = re.compile(rf"https://{re.escape(HOSTED_HOST)}(:443)?/*", re.IGNORECASE)
_warned_hosted_default = False
# Agent runs and tasks: their prompts and results must not go to the control plane from a plane workspace.
_NOT_ON_PLANE = re.compile(r"/v1/(runs|agents/[^/]+/(run|tasks))(/|$)")
# Reading one run or task the control plane already holds. The request carries only its id, so it goes there.
_HELD = re.compile(r"/v1/(runs/(?!pinned$)[^/]+|agents/(?!me/)[^/]+/tasks/[^/]+)$")
_TASK = re.compile(r"/v1/agents/[^/]+/tasks(/|$)")
# A run to create or read. A pinned run and the one-answer agent run (/v1/agents/{id}/run) have no side on a plane.
_RUN = re.compile(r"/v1/runs(/(?!pinned$)[^/]+)?$")
_CONTROL = re.compile(r"/v1/(agents|auth/keys|keys|deployments|audit|metering|environments|workflows|skills|voice)(/|$)")


def resolve_control_url(control_url: Optional[str]) -> Optional[str]:
    return control_url or os.environ.get("FORGEBENCH_CONTROL_URL") or None


def require_base_url(base_url: Optional[str], control_url: Optional[str]) -> None:
    """A control address with no base address would send prompts and the key to the hosted default.

    Refused, except for the hosted address itself exported in the environment, which our docs tell people to do.
    """
    global _warned_hosted_default
    control = resolve_control_url(control_url)
    if base_url or os.environ.get("FORGEBENCH_BASE_URL") or control is None:
        return
    if control_url or not _HOSTED_URL.fullmatch(control):
        raise BaseURLRequiredError(
            "A control-plane address is set without a base address, so model calls would go to the hosted "
            "default. Set base_url (or FORGEBENCH_BASE_URL) to your data plane, or to https://api.forgebench.ai "
            "if you have none; nothing was sent"
        )
    if not _warned_hosted_default:
        _warned_hosted_default = True
        logging.getLogger("forgebench").warning(
            "forgebench: FORGEBENCH_CONTROL_URL is set and FORGEBENCH_BASE_URL is not, so model calls go to "
            "https://api.forgebench.ai. With a data plane, set FORGEBENCH_BASE_URL to it."
        )


class Addresses:
    def __init__(self, base_url: str, control_url: Optional[str]) -> None:
        self.base_url = base_url.rstrip("/") + "/"
        self.control_url = control_url.rstrip("/") + "/" if control_url else None
        parts = urlsplit(self.base_url)
        cannot_be = parts.scheme != "https" or parts.hostname == HOSTED_HOST or self.control_url == self.base_url
        #: Whether ``base_url`` is a data plane; None until it has answered.
        self.plane: Optional[bool] = False if cannot_be else None
        #: Whether that plane lists ``agent_tasks``, and ``agent_runs``.
        self.agent_tasks = False
        self.agent_runs = False
        self._ask_after = 0.0  # time.monotonic()

    def _listed(self, route: str) -> bool:
        """Whether the plane lists the feature a task or run ``route`` needs."""
        if _TASK.match(route):
            return self.agent_tasks
        return bool(_RUN.match(route)) and self.agent_runs

    def url(self, path: str, *, from_control: bool = False) -> Optional[str]:
        """Where ``path`` goes, or None when that depends on :attr:`plane` and it is not known yet. A call whose
        address gave no answer goes to ``base_url``.

        ``from_control``: the plane does not hold this run or task, so it is read from the control plane.
        """
        route = "/" + path.lstrip("/")
        held = bool(_HELD.match(route))
        # Once, and before the features: another thread's answer may arrive while this one is being used.
        plane = self.plane
        if plane and self._listed(route) and not from_control:
            return self.base_url + path.lstrip("/")
        not_on_plane = not held and bool(_NOT_ON_PLANE.match(route))
        control = held or (not not_on_plane and bool(_CONTROL.match(route)))
        base = self.base_url
        if control and self.control_url:
            # Which side holds a run or task depends on the address: while that is unknown, the read stays off the
            # control plane.
            if held and plane is None and not from_control:
                return None
            base = self.control_url
        elif control or not_on_plane:
            if plane is None:
                return None
            if plane and not_on_plane:
                turn_on = (
                    ". Agent tasks, and runs made with runs.create, may need to be turned on there first, and this app "
                    "restarted afterwards"
                )
                raise FeatureNotOnDataPlaneError(
                    f"{route} (agent runs and tasks) is not available on your own deployment yet; nothing was sent"
                    + (turn_on if _TASK.match(route) or _RUN.match(route) else "")
                )
            if plane:
                raise ControlURLRequiredError(
                    f"{route} is served by the control plane, and {self.base_url.rstrip('/')} is a data plane. "
                    "Set control_url (or FORGEBENCH_CONTROL_URL) to your Forgebench control-plane address; "
                    "nothing was sent"
                )
        return base + path.lstrip("/")

    def probe(self, client: "httpx.Client | httpx.AsyncClient") -> httpx.Request:
        request = client.build_request("GET", self.base_url + "health", timeout=5.0)
        request.headers.pop("authorization", None)
        return request

    def may_ask(self) -> bool:
        return time.monotonic() >= self._ask_after

    def learn(self, response: Optional[httpx.Response]) -> None:
        """Keep the address's answer. Only a 200 with a JSON object says what the address is: until one comes the
        call goes to ``base_url``. No answer (None), a 429 or a 5xx is asked again next time; anything else, a login
        page included, after :data:`ASK_AGAIN_S`."""
        if response is None or response.status_code == 429 or response.status_code >= 500:
            return
        body = None
        if response.status_code == 200:
            try:
                body = response.json()
            except ValueError:
                pass
        if not isinstance(body, dict):
            self._ask_after = time.monotonic() + ASK_AGAIN_S
            return
        plane = body.get("own_data_plane") is True
        features = body.get("features")
        # Written before ``plane``, and url() reads them the other way round: who sees the answer sees the features.
        listed = features if plane and isinstance(features, list) else []
        self.agent_tasks = "agent_tasks" in listed
        self.agent_runs = "agent_runs" in listed
        self.plane = plane

    def read_from_control(self, method: str, path: str, response: httpx.Response) -> bool:
        """Whether to read a run or task from the control plane too, after ``base_url`` answered ``response``: it was
        made before the workspace moved, so the plane does not hold it, or the plane serves the feature to other
        workspaces only. Decided by where the read was sent: what is known about the address may have changed since."""
        route = "/" + path.lstrip("/")
        if method != "GET" or not self.control_url or self.control_url == self.base_url:
            return False
        if not _HELD.match(route):
            return False
        sent = (response.history or [response])[0].request.url
        if sent.copy_with(query=None) != httpx.URL(self.base_url + path.lstrip("/")):
            return False
        if response.status_code == 404:
            return True
        if response.status_code != 403:
            return False
        try:
            return response.json()["detail"]["code"] == FeatureNotOnDataPlaneError.code
        except (ValueError, KeyError, TypeError):
            return False

    def resolve(self, client: httpx.Client, path: str, *, from_control: bool = False) -> str:
        url = self.url(path, from_control=from_control)
        if url is None and self.may_ask():
            try:
                response = client.send(self.probe(client))
            except Exception:  # noqa: BLE001 - the check is advisory: it never fails a call
                response = None
            self.learn(response)
            url = self.url(path)
        return url or self.base_url + path.lstrip("/")

    async def aresolve(self, client: httpx.AsyncClient, path: str, *, from_control: bool = False) -> str:
        url = self.url(path, from_control=from_control)
        if url is None and self.may_ask():
            try:
                response = await client.send(self.probe(client))
            except Exception:  # noqa: BLE001 - the check is advisory: it never fails a call
                response = None
            self.learn(response)
            url = self.url(path)
        return url or self.base_url + path.lstrip("/")
