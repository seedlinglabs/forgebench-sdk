"""client.skills: the registry in Langfuse's Skills API shape.

Offline: the control plane is mocked with respx. The server side is pinned in
apps/control-plane/tests/test_skill_langfuse_sync.py.
"""

from __future__ import annotations

import json

import httpx
import pytest
import respx

from forgebench import Forgebench, NotFoundError, skills_available

BASE = "http://testserver"
VERSION = {
    "id": "v-2", "skill_id": "s-1", "name": "expense-review", "repository": "finance",
    "langfuse_name": "finance-expense-review", "ref": "skill:finance/expense-review@2", "description": "d",
    "version": 2, "labels": ["production", "latest"], "files": [{"path": "SKILL.md"}], "origin": "forgebench",
}


@pytest.fixture
def fb():
    return Forgebench(api_key="sk", base_url=BASE, max_retries=0)


@respx.mock
def test_get_passes_the_selector_the_way_langfuse_takes_it(fb):
    route = respx.get(f"{BASE}/v1/skills/resolve").mock(return_value=httpx.Response(200, json=VERSION))
    fb.skills.get("finance-expense-review")
    fb.skills.get("finance-expense-review", label="staging", include_content=True)
    fb.skills.get("finance/expense-review", version=2)
    assert [dict(c.request.url.params) for c in route.calls] == [
        {"name": "finance-expense-review"},
        {"name": "finance-expense-review", "label": "staging", "include_content": "true"},
        {"name": "finance/expense-review", "version": "2"},
    ]
    with pytest.raises(ValueError):
        fb.skills.get("x", label="a", version=1)


@respx.mock
def test_missing_label_is_not_found_not_a_fallback(fb):
    respx.get(f"{BASE}/v1/skills/resolve").mock(return_value=httpx.Response(404, json={"detail": "skill version not found"}))
    with pytest.raises(NotFoundError):
        fb.skills.get("finance-expense-review")


@respx.mock
def test_create_version_publishes_the_body_without_frontmatter(fb):
    respx.get(f"{BASE}/v1/skills/resolve").mock(return_value=httpx.Response(200, json={**VERSION, "version": 3}))
    publish = respx.post(f"{BASE}/v1/skills/s-1/versions").mock(return_value=httpx.Response(201, json={"version": 3}))
    out = fb.skills.create_version(
        "finance-expense-review",
        skill_md='---\nname: finance-expense-review\ndescription: "Check: dates"\n---\nCheck the receipt date.\n',
    )
    assert out["version"] == 3
    assert json.loads(publish.calls[0].request.content) == {"skill_md": "Check the receipt date.", "description": "Check: dates"}


@respx.mock
def test_create_version_creates_an_unknown_skill(fb):
    respx.get(f"{BASE}/v1/skills/resolve").mock(side_effect=[
        httpx.Response(404, json={"detail": "skill not found"}),
        httpx.Response(200, json={**VERSION, "version": 1}),
    ])
    create = respx.post(f"{BASE}/v1/skills").mock(
        return_value=httpx.Response(201, json={"name": "new-skill", "repository": "default", "install_name": None})
    )
    fb.skills.create_version("new-skill", skill_md="Body", description="New")
    assert json.loads(create.calls[0].request.content) == {
        "name": "new-skill", "repository": "default", "description": "New", "skill_md": "Body",
    }


@respx.mock
def test_set_labels_puts_on_the_resolved_version(fb):
    respx.get(f"{BASE}/v1/skills/resolve").mock(return_value=httpx.Response(200, json=VERSION))
    put = respx.put(f"{BASE}/v1/skills/s-1/versions/2/labels").mock(return_value=httpx.Response(200, json=[]))
    fb.skills.set_labels("finance-expense-review", 2, ["production"])
    assert json.loads(put.calls[0].request.content) == {"labels": ["production"]}


def test_skills_available_metadata():
    assert skills_available(VERSION, {"name": "other"}) == {
        "skills_available": [{"name": "finance-expense-review", "version": 2}, {"name": "other"}]
    }
