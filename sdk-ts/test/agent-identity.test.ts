/**
 * Signing a chat in a backend, and checking the end user in a tool server. Same contract as
 * packages/sdk-py/tests/test_agent_identity.py. Statements of the deployment are made here with `node:crypto`, not with
 * the SDK's own code.
 */

import { test } from "node:test";
import assert from "node:assert/strict";
import { createHash, generateKeyPairSync, randomUUID, sign as signRaw, verify as verifyRaw } from "node:crypto";
import type { KeyObject } from "node:crypto";
import { readFileSync } from "node:fs";

import { ChatSigner, SUBJECT_META_KEY, SubjectCheck, SubjectRefused, fetchSubjectKeys } from "../dist/index.js";
import type { ChatSignerOptions, Opening, SubjectCheckOptions } from "../dist/index.js";

const CONTRACT = JSON.parse(
  readFileSync(new URL("../../sdk-contract/agent-identity.json", import.meta.url), "utf8"),
);
const ISSUER = "https://agents.example.test";
const SERVER = "https://orders.example.test/mcp";
const WORKSPACE = randomUUID();
const AGENT = randomUUID();
const TOOL = "list_orders";
const NOW = 1_800_000_000;
const FACTS = { customer: "marker-4711" };

const pair = () => generateKeyPairSync("ec", { namedCurve: "P-256" });
const KEY = pair();
const OTHER = pair();
const HEADER = { alg: "ES256", typ: "forgebench-subject+jws", kid: "k0" };

const b64 = (value: unknown) => Buffer.from(JSON.stringify(value)).toString("base64url");
const jwks = (...keys: Array<{ publicKey: KeyObject }>) => ({
  keys: keys.map((key, n) => ({ ...key.publicKey.export({ format: "jwk" }), kid: `k${n}` })),
});

function statement(over: Record<string, unknown> = {}, header: object = HEADER, key = KEY, facts?: string): string {
  const claims = {
    iss: ISSUER, aud: SERVER, workspace: WORKSPACE, environment: "prod", agent: AGENT, session: "ref", tool: TOOL,
    jti: randomUUID(), iat: NOW, exp: NOW + 60, subject: FACTS, level: "verified", ...over,
  };
  // ``facts``: the subject as text, for a number that JSON.stringify would round first.
  const body = JSON.stringify(claims).replace(JSON.stringify(FACTS), (whole) => facts ?? whole);
  const signed = `${b64(header)}.${Buffer.from(body).toString("base64url")}`;
  const signature = signRaw("sha256", Buffer.from(signed), { key: key.privateKey, dsaEncoding: "ieee-p1363" });
  return `${signed}.${signature.toString("base64url")}`;
}

const meta = (text: unknown) => ({ [SUBJECT_META_KEY]: text, progressToken: 1 });
const checker = (over: Partial<SubjectCheckOptions> = {}) =>
  new SubjectCheck({
    issuer: ISSUER, audience: SERVER, workspace: WORKSPACE, accept: "verified", keys: jwks(KEY), clock: () => NOW + 5, ...over,
  });

async function refused(check: SubjectCheck, what: unknown, reason: string, tool = TOOL): Promise<void> {
  await assert.rejects(check.check(what, tool), (error: unknown) => {
    assert.ok(error instanceof SubjectRefused);
    assert.equal(error.reason, reason);
    assert.ok(!error.message.includes("marker"));
    return true;
  });
}

test("the statement has the fields of the contract", () => {
  const [head, body] = statement().split(".").map((part) => part && Buffer.from(part, "base64url").toString());
  assert.deepEqual(Object.keys(JSON.parse(head!)).sort(), CONTRACT.header);
  assert.deepEqual(Object.keys(JSON.parse(body!)).sort(), CONTRACT.subject.claims);
  assert.equal(SUBJECT_META_KEY, CONTRACT.subject.meta_key);
});

test("a good statement says whose data may be read", async () => {
  assert.deepEqual(await checker({ environment: "prod", agent: AGENT }).check(meta(statement()), TOOL), {
    subject: FACTS, level: "verified", session: "ref", environment: "prod", agent: AGENT,
  });
});

const ELSEWHERE: Array<[string, Record<string, unknown>]> = [
  ["audience", { aud: "https://weather.example.test/mcp" }], ["audience", { aud: undefined }], ["audience", { aud: [SERVER] }],
  ["issuer", { iss: "https://other.example.test" }], ["tool", { tool: "delete_order" }], ["tool", { tool: undefined }],
  // At the same server too: issuer and key are the same for all workspaces of a deployment.
  ["workspace", { workspace: randomUUID() }], ["workspace", { workspace: undefined }],
  ["environment", { environment: "dev" }], ["agent", { agent: randomUUID() }],
  ["level", { level: "claimed" }], ["form", { level: "sure" }], ["form", { jti: undefined }], ["form", { subject: "4711" }],
  ["form", { subject: ["4711"] }], ["form", { exp: NOW + 61 }], ["form", { exp: undefined }], ["form", { iat: `${NOW}` }],
  ["expired", { iat: NOW - 60, exp: NOW }], ["not_yet", { iat: NOW + 40, exp: NOW + 90 }],
];
for (const [reason, over] of ELSEWHERE) {
  test(`refused, ${reason}: ${JSON.stringify(over)}`, async () => {
    await refused(checker({ environment: "prod", agent: AGENT }), meta(statement(over)), reason);
  });
}

test("a number that JavaScript would round is refused, never answered with another one", async () => {
  for (const facts of [
    '{"customer":9007199254740993}', '{"customer":-9007199254740993}', '{"of":[{"customer":123456789012345678}]}',
  ]) {
    await refused(checker(), meta(statement({}, HEADER, KEY, facts)), "form");
  }
  const exact = '{"customer":9007199254740991,"share":0.5,"text":"9007199254740993"}';
  assert.deepEqual((await checker().check(meta(statement({}, HEADER, KEY, exact)), TOOL)).subject, JSON.parse(exact));
});

test("it is good for 60 seconds and not one more", async () => {
  await checker({ clock: () => NOW + 59.9 }).check(meta(statement()), TOOL);
  for (const seconds of [60, 61]) await refused(checker({ clock: () => NOW + seconds }), meta(statement()), "expired");
});

test("each statement is good once, also for two calls at the same time", async () => {
  const check = checker();
  const text = statement();
  await refused(check, meta(text), "tool", "delete_order"); // a refusal does not use it up
  const both = await Promise.allSettled([check.check(meta(text), TOOL), check.check(meta(text), TOOL)]);
  assert.deepEqual(both.map((one) => one.status).sort(), ["fulfilled", "rejected"]);
  await refused(check, meta(text), "used");
  await check.check(meta(statement()), TOOL);
});

test("a shared memory is asked as well", async () => {
  const seen = new Map<string, number>();
  const firstUse = async (jti: string, until: number) => !seen.has(jti) && seen.set(jti, until).has(jti);
  const text = statement();
  await checker({ firstUse }).check(meta(text), TOOL);
  await refused(checker({ firstUse }), meta(text), "used");
  assert.deepEqual([...seen.values()], [NOW + 60]);
});

test("a call without a statement, or with another form, is refused", async () => {
  for (const what of [undefined, null, {}, [], "text", { [SUBJECT_META_KEY]: null }]) await refused(checker(), what, "missing");
  const good = statement();
  for (const text of [7, "", `${good}=`, `${good}.x`, good.slice(0, good.lastIndexOf(".")), "a".repeat(30_000)]) {
    await refused(checker(), meta(text), "form");
  }
});

test("another header or key is refused", async () => {
  for (const over of [
    { alg: "none" }, { alg: "HS256" }, { typ: "forgebench-open+jws" }, { typ: undefined }, { kid: 0 },
    { jwk: jwks(OTHER).keys[0] }, { jku: "https://x.example.test" },
  ]) {
    await refused(checker(), meta(statement({}, { ...HEADER, ...over })), "header");
  }
  await refused(checker(), meta(statement({}, HEADER, OTHER)), "signature");
  await refused(checker(), meta(statement({}, { ...HEADER, kid: "k1" })), "unknown_key");
  const [head, , signature] = statement().split(".");
  await refused(checker(), meta(`${head}.${b64({ subject: { customer: "1" } })}.${signature}`), "signature");
});

test("the developer must say verified or claimed, and which workspace", async () => {
  assert.equal((await checker({ accept: "claimed" }).check(meta(statement({ level: "claimed" })), TOOL)).level, "claimed");
  assert.equal((await checker({ accept: "claimed" }).check(meta(statement()), TOOL)).level, "verified");
  for (const name of ["accept", "workspace"]) assert.throws(() => checker({ [name]: undefined }), TypeError);
  // @ts-expect-error `level` has no default
  const opening: Opening = { endUser: "user-1", subject: FACTS };
  await assert.rejects(signer().open(opening), TypeError);
});

test("a last slash of an address does not matter", async () => {
  await checker({ issuer: `${ISSUER}/`, audience: `${SERVER}/` }).check(meta(statement()), TOOL);
  await refused(checker(), meta(statement({ aud: `${SERVER}/other` })), "audience");
});

test("fetched keys are fetched again for a new one, but not for every call, and after a failure", async () => {
  let now = NOW;
  let answer = jwks(OTHER);
  let down = true;
  const asked: number[] = [];
  const keys = async () => {
    asked.push(now);
    if (down) throw new Error("not reached");
    return answer;
  };
  const check = checker({ keys, clock: () => now });
  const second = (over = {}) => meta(statement(over, { ...HEADER, kid: "k1" }));
  await assert.rejects(check.check(second(), TOOL), /not reached/);
  down = false;
  await refused(check, second(), "unknown_key");
  answer = jwks(OTHER, KEY);
  await refused(check, second(), "unknown_key");
  assert.deepEqual(asked, [NOW, NOW]);
  now = NOW + 60;
  await check.check(second({ iat: now, exp: now + 60 }), TOOL);
  assert.deepEqual(asked, [NOW, NOW, NOW + 60]);
});

test("a known key waits for no fetch that somebody's unknown one started", async () => {
  let now = NOW;
  let answers: () => Promise<ReturnType<typeof jwks>> = async () => jwks(KEY);
  const check = checker({ keys: () => answers(), clock: () => now });
  await check.check(meta(statement()), TOOL);
  now = NOW + 60;
  const fresh = () => meta(statement({ iat: now, exp: now + 60 }));
  const unknown = () => meta(statement({ iat: now, exp: now + 60 }, { ...HEADER, kid: "k9" }));
  let fail: (error: Error) => void = () => {};
  answers = () => new Promise((_, reject) => { fail = reject; });
  const waiting = assert.rejects(check.check(unknown(), TOOL), /gone/);
  await check.check(fresh(), TOOL);
  fail(new Error("gone"));
  await waiting;
  await check.check(fresh(), TOOL);
  answers = async () => jwks(KEY);
  await refused(check, unknown(), "unknown_key");
});

test("pinned keys without a usable one are an error at the start", () => {
  for (const keys of [{ keys: [] }, { keys: [{ kty: "oct", kid: "k0" }] }, {} as { keys: [] }]) {
    assert.throws(() => checker({ keys }), TypeError);
  }
});

test("the keys of a deployment", async () => {
  const asked: string[] = [];
  const answers = (status: number) => (async (url: string | URL | Request) => {
    asked.push(String(url));
    return new Response(JSON.stringify(jwks(KEY)), { status });
  }) as typeof fetch;
  const keys = await fetchSubjectKeys(`${ISSUER}/`, { fetch: answers(200) });
  await checker({ keys }).check(meta(statement()), TOOL);
  assert.deepEqual(asked, [ISSUER + CONTRACT.subject.keys_path]);
  await assert.rejects(fetchSubjectKeys(ISSUER, { fetch: answers(503) }), /503/);
});

// --- the backend ----------------------------------------------------------------------------------------------------

const PEM = KEY.privateKey.export({ type: "pkcs8", format: "pem" }) as string;
const signer = (over: Partial<ChatSignerOptions> = {}) =>
  new ChatSigner({ privateKey: PEM, address: `${ISSUER}/`, workspace: WORKSPACE, environment: "prod", agent: AGENT, ...over });
const OPENING: Opening = { endUser: "user-1", subject: FACTS, level: "verified", now: NOW + 0.9 };

test("an opening is what the deployment expects", async () => {
  const text = await signer().open(OPENING);
  const [head, body, signature] = text.split(".") as [string, string, string];
  assert.ok(verifyRaw("sha256", Buffer.from(`${head}.${body}`), { key: KEY.publicKey, dsaEncoding: "ieee-p1363" },
    Buffer.from(signature, "base64url")));
  const der = KEY.publicKey.export({ type: "spki", format: "der" });
  assert.deepEqual(JSON.parse(Buffer.from(head, "base64url").toString()), {
    alg: "ES256", typ: CONTRACT.opening.typ, kid: `sha256:${createHash("sha256").update(der).digest("hex")}`,
  });
  const claims = JSON.parse(Buffer.from(body, "base64url").toString());
  assert.deepEqual(Object.keys(claims).sort(), CONTRACT.opening.claims);
  const { jti, ...others } = claims;
  assert.match(jti, /^[!-~]{16,64}$/);
  assert.deepEqual(others, {
    aud: ISSUER, workspace: WORKSPACE, environment: "prod", agent: AGENT, iat: NOW, exp: NOW + 60, end_user: "user-1",
    subject: FACTS, level: "verified", channel: "chat",
  });
  assert.notEqual((await signer().open(OPENING)).split(".")[1], body);
});

test("an opening that the deployment would refuse is not signed", async () => {
  const wrong: Array<Record<string, unknown>> = [
    { endUser: "" }, { endUser: "x".repeat(257) }, { subject: ["4711"] }, { subject: { a: "x".repeat(4096) } },
    { channel: "mail" }, { level: "Verified" }, { subject: { customer: 2 ** 53 } }, { subject: { a: [{ b: -(2 ** 53) }] } },
  ];
  for (const over of wrong) await assert.rejects(signer().open({ ...OPENING, ...over } as Opening), TypeError);
  await signer().open({ ...OPENING, endUser: "\u{1F600}".repeat(200) }); // counted as the deployment counts
});

test("another key signs nothing and is not repeated", async () => {
  const p384 = generateKeyPairSync("ec", { namedCurve: "P-384" }).privateKey.export({ type: "pkcs8", format: "pem" });
  for (const privateKey of ["marker", p384 as string]) {
    await assert.rejects(signer({ privateKey }).open(OPENING), (error: unknown) =>
      error instanceof TypeError && !error.message.includes("marker") && (error as { cause?: unknown }).cause === undefined);
  }
});
