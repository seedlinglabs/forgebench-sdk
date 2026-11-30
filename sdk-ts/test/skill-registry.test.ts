/** skills.* — the registry in Langfuse's Skills API shape. The server side is pinned in
 * apps/control-plane/tests/test_skill_langfuse_sync.py. */

import { test } from "node:test";
import assert from "node:assert/strict";

import { Forgebench, NotFoundError, skillsAvailable, splitSkillMd } from "../dist/index.js";

interface Seen {
  url: string;
  method: string;
  body: any;
}

const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });

function client(route: (s: Seen) => Response) {
  const calls: Seen[] = [];
  const fetchMock: typeof fetch = async (input, init) => {
    const seen = {
      url: String(input).replace("http://cp.test", ""),
      method: (init?.method ?? "GET").toUpperCase(),
      body: typeof init?.body === "string" ? JSON.parse(init.body) : null,
    };
    calls.push(seen);
    return route(seen);
  };
  return { fb: new Forgebench({ baseUrl: "http://cp.test", apiKey: "sk", fetch: fetchMock, maxRetries: 0 }), calls };
}

const VERSION = {
  id: "v-2", skill_id: "s-1", name: "expense-review", repository: "finance", langfuse_name: "finance-expense-review",
  ref: "skill:finance/expense-review@2", description: "d", version: 2, labels: ["production", "latest"],
  files: [{ path: "SKILL.md" }], origin: "forgebench",
};

test("get passes the selector the way Langfuse takes it", async () => {
  const { fb, calls } = client(() => json(VERSION));
  await fb.skills.get("finance-expense-review");
  await fb.skills.get("finance-expense-review", { label: "staging", includeContent: true });
  await fb.skills.get("finance/expense-review", { version: 2 });
  assert.deepEqual(calls.map((c) => c.url), [
    "/v1/skills/resolve?name=finance-expense-review",
    "/v1/skills/resolve?name=finance-expense-review&label=staging&include_content=true",
    "/v1/skills/resolve?name=finance%2Fexpense-review&version=2",
  ]);
  await assert.rejects(fb.skills.get("x", { label: "a", version: 1 }), /either label or version/);
});

test("createVersion publishes on an existing skill, body without frontmatter", async () => {
  const { fb, calls } = client((s) => (s.method === "POST" ? json({ version: 3 }, 201) : json({ ...VERSION, version: 3 })));
  const out = await fb.skills.createVersion("finance-expense-review", {
    skillMd: '---\nname: finance-expense-review\ndescription: "Check: dates"\n---\nCheck the receipt date.\n',
  });
  assert.equal(out.version, 3);
  assert.deepEqual(calls[1], {
    url: "/v1/skills/s-1/versions", method: "POST", body: { skill_md: "Check the receipt date.", description: "Check: dates" },
  });
});

test("createVersion creates the skill when the name is unknown", async () => {
  let resolved = 0;
  const { fb, calls } = client((s) => {
    if (s.method === "POST") return json({ name: "new-skill", repository: "default", install_name: null }, 201);
    return resolved++ === 0 ? json({ detail: "skill not found" }, 404) : json({ ...VERSION, version: 1 });
  });
  await fb.skills.createVersion("new-skill", { skillMd: "Body", description: "New" });
  assert.deepEqual(calls[1]!.body, { name: "new-skill", repository: "default", description: "New", skill_md: "Body" });
  assert.equal(calls[2]!.url, "/v1/skills/resolve?name=default%2Fnew-skill&version=1");
});

test("setLabels resolves the version, then PUTs its labels", async () => {
  const { fb, calls } = client((s) => (s.method === "PUT" ? json([]) : json(VERSION)));
  await fb.skills.setLabels("finance-expense-review", 2, ["production"]);
  assert.deepEqual(calls.map((c) => [c.method, c.url, c.body]), [
    ["GET", "/v1/skills/resolve?name=finance-expense-review&version=2", null],
    ["PUT", "/v1/skills/s-1/versions/2/labels", { labels: ["production"] }],
  ]);
});

test("a missing label is a NotFoundError, not a fallback", async () => {
  const { fb } = client(() => json({ detail: "skill version not found" }, 404));
  await assert.rejects(fb.skills.get("finance-expense-review"), NotFoundError);
});

test("skillsAvailable and splitSkillMd", () => {
  assert.deepEqual(skillsAvailable(VERSION, { name: "other" }), {
    skills_available: [{ name: "finance-expense-review", version: 2 }, { name: "other" }],
  });
  assert.deepEqual(splitSkillMd("no frontmatter"), ["no frontmatter", undefined]);
});
