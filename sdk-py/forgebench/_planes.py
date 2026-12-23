"""Which of an app's two addresses a request goes to (FB-2193).

``base_url`` is where the app talks: the data plane, for a workspace that has one. ``control_url`` is the control
plane, for the methods only it serves. The patterns mirror the server's route list
(packages/route-contract/routes.json); tests check every method against it.

The SDK asks ``base_url`` whether it is a data plane (``GET /health``, no key) only when the answer changes what
happens: before a control-plane or runs method, never for a model call. It asks only an address that can be a plane:
a plane's address is https (the control plane accepts no other, bar loopback in development), and the hosted address
is not one.
"""

from __future__ import annotations

import logging
import os
import re
from typing import Optional
from urllib.parse import urlsplit

import httpx

from ._exceptions import BaseURLRequiredError, ControlURLRequiredError, FeatureNotOnDataPlaneError

HOSTED_HOST = "api.forgebench.ai"
_HOSTED_URL = re.compile(rf"https://{re.escape(HOSTED_HOST)}(:443)?/*", re.IGNORECASE)
_warned_hosted_default = False
# Agent runs and tasks: their prompts and results have no home on a plane, and must not go to the control plane.
_NOT_ON_PLANE = re.compile(r"/v1/(runs|agents/[^/]+/(run|tasks))(/|$)")
# Reading one run or task the control plane already holds. The request carries only its id, so it goes there.
_HELD = re.compile(r"/v1/(runs/(?!pinned$)[^/]+|agents/(?!me/)[^/]+/tasks/[^/]+)$")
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

    def url(self, path: str) -> Optional[str]:
        """Where ``path`` goes, or None when that depends on :attr:`plane` and it is not known yet."""
        route = "/" + path.lstrip("/")
        held = bool(_HELD.match(route))
        not_on_plane = not held and bool(_NOT_ON_PLANE.match(route))
        control = held or (not not_on_plane and bool(_CONTROL.match(route)))
        base = self.base_url
        if control and self.control_url:
            base = self.control_url
        elif control or not_on_plane:
            if self.plane is None:
                return None
            if self.plane and not_on_plane:
                raise FeatureNotOnDataPlaneError(
                    f"{route} (agent runs and tasks) is not available on your own deployment yet; nothing was sent"
                )
            if self.plane:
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

    def learn(self, response: Optional[httpx.Response]) -> None:
        """Keep the address's answer. No answer (None), a 429 or a 5xx is asked again next time, and until then
        the call goes to ``base_url`` as it always did."""
        if response is None or response.status_code == 429 or response.status_code >= 500:
            return
        try:
            self.plane = response.json().get("own_data_plane") is True
        except (ValueError, AttributeError):
            self.plane = False

    def resolve(self, client: httpx.Client, path: str) -> str:
        url = self.url(path)
        if url is None:
            try:
                response = client.send(self.probe(client))
            except Exception:  # noqa: BLE001 - the check is advisory: it never fails a call
                response = None
            self.learn(response)
            url = self.url(path)
        return url or self.base_url + path.lstrip("/")

    async def aresolve(self, client: httpx.AsyncClient, path: str) -> str:
        url = self.url(path)
        if url is None:
            try:
                response = await client.send(self.probe(client))
            except Exception:  # noqa: BLE001 - the check is advisory: it never fails a call
                response = None
            self.learn(response)
            url = self.url(path)
        return url or self.base_url + path.lstrip("/")
