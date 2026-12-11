"""Deployment selection and its returned release identity survive SDK boundaries."""
import json

import httpx
import pytest

from forgebench import AsyncForgebench, Forgebench
from forgebench.types import Run

DEPLOYMENT = "11111111-1111-4111-8111-111111111111"
VERSION = "22222222-2222-4222-8222-222222222222"


def endpoint(request, version):
    body = json.loads(request.content)
    expected_path = "/v1/runs/pinned" if version is not None else "/v1/runs"
    assert body.get("deployment_version_id") == version
    assert request.method == "POST" and request.url.path == expected_path
    assert body["deployment_id"] == DEPLOYMENT
    return httpx.Response(202, json={
        "id": "run", "status": "queued", "model": "mock-gpt",
        "deployment_version_id": VERSION,
    })


@pytest.mark.parametrize("version", [None, VERSION])
def test_sync_deployment_run_retains_selected_release(version):
    with httpx.Client(transport=httpx.MockTransport(lambda request: endpoint(request, version))) as http:
        with Forgebench(api_key="fixture", base_url="https://unit.invalid", http_client=http) as client:
            result = client.runs.create(deployment_id=DEPLOYMENT, deployment_version_id=version, input={"message": "hello"})
    assert result.deployment_version_id == VERSION


@pytest.mark.asyncio
@pytest.mark.parametrize("version", [None, VERSION])
async def test_async_deployment_run_retains_selected_release(version):
    async with httpx.AsyncClient(transport=httpx.MockTransport(lambda request: endpoint(request, version))) as http:
        async with AsyncForgebench(api_key="fixture", base_url="https://unit.invalid", http_client=http) as client:
            result = await client.runs.create(deployment_id=DEPLOYMENT, deployment_version_id=version, input={"message": "hello"})
    assert result.deployment_version_id == VERSION


def test_legacy_server_without_release_receipt_still_decodes():
    assert Run.from_dict({"id": "legacy", "status": "queued", "model": "mock-gpt"}).deployment_version_id is None


def test_pin_refusal_code_reaches_the_caller():
    """A pinned-run refusal's code and remediation survive the SDK (L-7)."""
    from forgebench import ConflictError

    detail = {"code": "deployment_version_inactive", "message": "Pin the active version, or allow historical versions."}
    transport = httpx.MockTransport(lambda request: httpx.Response(409, json={"detail": detail}))
    with httpx.Client(transport=transport) as http:
        with Forgebench(api_key="fixture", base_url="https://unit.invalid", http_client=http) as client:
            with pytest.raises(ConflictError) as refused:
                client.runs.create(deployment_id=DEPLOYMENT, deployment_version_id=VERSION, input={"message": "hello"})
    assert refused.value.code == "deployment_version_inactive"
    assert refused.value.message == detail["message"]
