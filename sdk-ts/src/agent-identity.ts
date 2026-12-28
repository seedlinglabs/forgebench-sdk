/**
 * Who the end user of an agent's chat is: signed by your backend, checked in your tool server.
 *
 * - **Your backend** signs the opening of a chat with `ChatSigner`. The key pair is yours (`forgebench agent key new`);
 *   its public half stands in your agents file under `backends`.
 * - **Your tool server** checks with `SubjectCheck` what your deployment sends along with a tool call, and gets back
 *   whose data the call may read. The model never sees it and cannot make it up.
 *
 * Both run on a server. Never put the private key into a browser.
 */

import { ForgebenchError } from "./errors.js";

/** Where the statement stands in the `_meta` of an MCP `tools/call`. */
export const SUBJECT_META_KEY = "ai.forgebench/subject";
/** Where a deployment publishes the keys that it signs with. */
export const SUBJECT_KEYS_PATH = "/v1/agent-runtime/subject-keys";

export type IdentityLevel = "verified" | "claimed";
export type SubjectRefusal = keyof typeof WHY;

const OPEN = "forgebench-open+jws";
const SUBJECT = "forgebench-subject+jws";
const LIFETIME_S = 60;
const CLOCK_DIFFERENCE_S = 30; // for a statement from a clock that is ahead of ours; never for one that is too old
const REFETCH_S = 60;
const MAX_STATEMENT = 24_576;
const MAX_SUBJECT = 4096;
const P256 = { name: "ECDSA", namedCurve: "P-256" } as const;
const ES256 = { name: "ECDSA", hash: "SHA-256" } as const;

const WHY = {
  missing: "the call carries no signed end user",
  form: "the statement is not a signed one",
  header: "the statement has another header than a signed end user has",
  unknown_key: "the statement is signed with a key that is not in the list",
  signature: "the signature does not fit the key",
  issuer: "the statement comes from another deployment",
  audience: "the statement is for another tool server",
  workspace: "the statement is for another workspace",
  environment: "the statement is for another environment",
  agent: "the statement is for another agent",
  tool: "the statement is for another tool",
  expired: "the statement is older than 60 seconds",
  not_yet: "the statement is from the future; check the clocks",
  level: "the end user is only claimed, and this tool wants a verified one",
  used: "the statement was used before",
} as const;

/** The call must not be answered. `reason` says which rule it was; the text never repeats the statement. */
export class SubjectRefused extends ForgebenchError {
  readonly reason: SubjectRefusal;
  constructor(reason: SubjectRefusal) {
    super(WHY[reason]);
    this.name = "SubjectRefused";
    this.reason = reason;
  }
}

type Json = Record<string, unknown>;

async function webCrypto(): Promise<Crypto> {
  if (globalThis.crypto?.subtle) return globalThis.crypto;
  // Node 18 has it only there. The name is a variable so that a bundler for the edge does not look for it.
  const name = "node:crypto";
  return ((await import(name)) as { webcrypto: Crypto }).webcrypto;
}

function encode(raw: Uint8Array): string {
  let text = "";
  for (const byte of raw) text += String.fromCharCode(byte);
  return btoa(text).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function bytesOf(base64: string): Uint8Array<ArrayBuffer> {
  const text = atob(base64);
  const raw = new Uint8Array(text.length);
  for (let i = 0; i < text.length; i++) raw[i] = text.charCodeAt(i);
  return raw;
}

/** base64url in its one spelling, or undefined. */
function decode(text: unknown): Uint8Array<ArrayBuffer> | undefined {
  if (typeof text !== "string" || !/^[A-Za-z0-9_-]+$/.test(text) || text.length % 4 === 1) return undefined;
  const raw = bytesOf(text.replace(/-/g, "+").replace(/_/g, "/") + "=".repeat((4 - (text.length % 4)) % 4));
  return encode(raw) === text ? raw : undefined;
}

function isObject(value: unknown): value is Json {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function object(raw: Uint8Array): Json | undefined {
  try {
    const value: unknown = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(raw));
    return isObject(value) ? value : undefined;
  } catch {
    return undefined;
  }
}

/** Whether no whole number in it is too large for JavaScript, which rounds such a one: another customer's, perhaps. */
function numbersAreExact(value: unknown): boolean {
  if (typeof value === "number") return !Number.isInteger(value) || Number.isSafeInteger(value);
  return typeof value !== "object" || value === null || Object.values(value).every(numbersAreExact);
}

const withoutSlash = (address: string): string => (address.endsWith("/") ? address.slice(0, -1) : address);

function address(value: string, name: string): string {
  if (typeof value !== "string" || !/^https?:\/\/[^/\s]/.test(value)) {
    throw new TypeError(`${name} must be an address that starts with https://`);
  }
  return withoutSlash(value);
}

function text(value: string, name: string): string {
  if (typeof value !== "string" || value === "") throw new TypeError(`${name} must be a text`);
  return value;
}

function workspaceId(value: string): string {
  if (typeof value !== "string" || !/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(value)) {
    throw new TypeError("workspace must be the id of your workspace");
  }
  return value.toLowerCase();
}

function isLevel(value: unknown): value is IdentityLevel {
  return value === "verified" || value === "claimed";
}

function level(value: IdentityLevel, name: string): IdentityLevel {
  if (!isLevel(value)) throw new TypeError(`${name} must be "verified" or "claimed"`);
  return value;
}

// --- your backend ---------------------------------------------------------------------------------------------------

export interface ChatSignerOptions {
  /** The PEM file that `forgebench agent key new` wrote. */
  privateKey: string;
  /** Your deployment's address for agents (`dataPlane.agents.address`). */
  address: string;
  /** Your workspace's id. */
  workspace: string;
  /** As in your agents file. */
  environment: string;
  agent: string;
}

export interface Opening {
  /** Your own reference for this person, up to 256 characters. */
  endUser: string;
  /**
   * The facts that tools may know, for example `{ customer: "4711" }`. Every tool that needs the end user gets all of
   * them. Put in what does not change during a chat, and ids as text: a whole number above 2^53 - 1 is refused.
   */
  subject: Record<string, unknown>;
  /**
   * `"verified"` if this person has signed in with you, `"claimed"` if they only said so. Only you know, so there is no
   * default: a caller's phone number alone is `"claimed"`.
   */
  level: IdentityLevel;
  /** Default `"chat"`. */
  channel?: "chat" | "voice";
  /** Seconds since 1970, for tests. */
  now?: number;
}

/** Signs openings of chats with your backend's key. */
export class ChatSigner {
  readonly #names: Json;
  readonly #pem: string;
  #key: Promise<{ key: CryptoKey; kid: string }> | undefined;

  constructor(options: ChatSignerOptions) {
    this.#names = {
      aud: address(options.address, "address"),
      workspace: workspaceId(options.workspace),
      environment: text(options.environment, "environment"),
      agent: text(options.agent, "agent"),
    };
    this.#pem = text(options.privateKey, "privateKey");
  }

  /**
   * The `statement` of `POST /v1/agents/{agent}/sessions`. Good for one use within 60 seconds: after a lost answer or a
   * 409 `statement_used`, sign a new one.
   */
  async open(opening: Opening): Promise<string> {
    if ([...text(opening.endUser, "endUser")].length > 256) throw new TypeError("endUser has at most 256 characters");
    if (!isObject(opening.subject)) throw new TypeError("subject must be an object");
    const channel = opening.channel ?? "chat";
    if (channel !== "chat" && channel !== "voice") throw new TypeError('channel must be "chat" or "voice"');
    if (new TextEncoder().encode(JSON.stringify(opening.subject)).length > MAX_SUBJECT) {
      throw new TypeError("subject has at most 4 KiB");
    }
    if (!numbersAreExact(opening.subject)) {
      throw new TypeError("subject holds a whole number above 2^53 - 1, which is not exact here: send ids as text");
    }
    const { subtle } = await webCrypto();
    const { key, kid } = await (this.#key ??= readPrivateKey(this.#pem));
    const issued = Math.floor(opening.now ?? Date.now() / 1000);
    const claims = {
      ...this.#names,
      iat: issued,
      exp: issued + LIFETIME_S,
      jti: await randomId(),
      end_user: opening.endUser,
      subject: opening.subject,
      level: level(opening.level, "level"),
      channel,
    };
    const signed = [{ alg: "ES256", typ: OPEN, kid }, claims]
      .map((part) => encode(new TextEncoder().encode(JSON.stringify(part))))
      .join(".");
    const signature = new Uint8Array(await subtle.sign(ES256, key, new TextEncoder().encode(signed)));
    return `${signed}.${encode(signature)}`;
  }
}

async function randomId(): Promise<string> {
  return encode((await webCrypto()).getRandomValues(new Uint8Array(24)));
}

async function readPrivateKey(pem: string): Promise<{ key: CryptoKey; kid: string }> {
  const { subtle } = await webCrypto();
  try {
    const found = /^\s*-{5}BEGIN PRIVATE KEY-{5}([A-Za-z0-9+/=\s]+)-{5}END PRIVATE KEY-{5}\s*$/.exec(pem);
    const der = bytesOf((found?.[1] ?? "").replace(/\s+/g, ""));
    // Read as extractable only to work out the public half, whose fingerprint names the key.
    const { kty, crv, x, y } = await subtle.exportKey("jwk", await subtle.importKey("pkcs8", der, P256, true, ["sign"]));
    const half = await subtle.importKey("jwk", { kty, crv, x, y } as JsonWebKey, P256, true, ["verify"]);
    const digest = new Uint8Array(await subtle.digest("SHA-256", await subtle.exportKey("spki", half)));
    const kid = "sha256:" + Array.from(digest, (byte) => byte.toString(16).padStart(2, "0")).join("");
    return { key: await subtle.importKey("pkcs8", der, P256, false, ["sign"]), kid };
  } catch {
    // Without the first error: its text could hold a part of the key.
    throw new TypeError("privateKey must be an unencrypted P-256 private key as PEM (PKCS #8)");
  }
}

// --- your tool server -----------------------------------------------------------------------------------------------

/** Whose data this one call may read. */
export interface Subject {
  /** The facts that your backend signed, for example `{ customer: "4711" }`. */
  subject: Record<string, unknown>;
  level: IdentityLevel;
  /** The same for all calls of one chat at this tool server. Not the chat's id, and different at each server. */
  session: string;
  environment: string;
  agent: string;
}

/** What `GET {issuer}/v1/agent-runtime/subject-keys` answers. */
export interface SubjectKeys {
  keys: ReadonlyArray<object>;
}

export interface SubjectCheckOptions {
  /** Your deployment's address for agents. */
  issuer: string;
  /** This tool server's own address, exactly as your agents file names it. */
  audience: string;
  /** Your workspace's id. It must be given, because every workspace of a deployment signs with the same key. */
  workspace: string;
  /** `"verified"` refuses an end user who is only claimed, `"claimed"` takes both. There is no default. */
  accept: IdentityLevel;
  /**
   * The keys, pinned, or a function that gets them, for example `() => fetchSubjectKeys(issuer)`. It is asked at the first
   * call and again, at most once a minute, when a statement names a key that is not in the list.
   */
  keys: SubjectKeys | (() => Promise<SubjectKeys>);
  /** Compared too when given, and worth giving. */
  environment?: string;
  agent?: string;
  /**
   * Several processes behind one address need one memory. Gets the statement's id and the time (seconds since 1970) after
   * which it can be forgotten, and says whether it is new; with Valkey: `SET id 1 NX EXAT time`.
   */
  firstUse?: (jti: string, expiresAt: number) => boolean | Promise<boolean>;
  /** Seconds since 1970, for tests. */
  clock?: () => number;
}

/** Checks the signed end user of a tool call. Make one per tool server and keep it: it remembers what it has seen. */
export class SubjectCheck {
  readonly #issuer: string;
  readonly #audience: string;
  readonly #wanted: ReadonlyArray<readonly ["workspace" | "environment" | "agent", string]>;
  readonly #accept: IdentityLevel;
  readonly #source: SubjectCheckOptions["keys"];
  readonly #firstUse: SubjectCheckOptions["firstUse"];
  readonly #clock: () => number;
  readonly #seen = new Map<string, number>();
  #keys: Map<string, CryptoKey> | undefined;
  #loading: Promise<Map<string, CryptoKey>> | undefined;
  #fetchedAt = -Infinity;

  constructor(options: SubjectCheckOptions) {
    this.#issuer = address(options.issuer, "issuer");
    this.#audience = address(options.audience, "audience");
    const wanted: Array<["workspace" | "environment" | "agent", string]> = [
      ["workspace", workspaceId(options.workspace)],
    ];
    if (options.environment !== undefined) wanted.push(["environment", text(options.environment, "environment")]);
    if (options.agent !== undefined) wanted.push(["agent", text(options.agent, "agent")]);
    this.#wanted = wanted;
    this.#accept = level(options.accept, "accept");
    this.#source = options.keys;
    if (typeof options.keys !== "function" && listed(options.keys).length === 0) {
      throw new TypeError("keys holds no P-256 public key");
    }
    this.#firstUse = options.firstUse;
    this.#clock = options.clock ?? (() => Date.now() / 1000);
  }

  /**
   * The end user of this call; rejects with `SubjectRefused`. Call it once per `tools/call`, before anything else.
   *
   * `meta`: the `_meta` of the call's `params`. `tool`: the name of the tool that is about to run.
   */
  async check(meta: unknown, tool: string): Promise<Subject> {
    text(tool, "tool");
    const statement = isObject(meta) ? meta[SUBJECT_META_KEY] : undefined;
    if (statement === undefined || statement === null) throw new SubjectRefused("missing");
    const claims = await this.#signed(statement);
    const now = this.#clock();

    if (typeof claims.iss !== "string" || withoutSlash(claims.iss) !== this.#issuer) throw new SubjectRefused("issuer");
    if (typeof claims.aud !== "string" || withoutSlash(claims.aud) !== this.#audience) {
      throw new SubjectRefused("audience");
    }
    for (const [claim, value] of this.#wanted) if (claims[claim] !== value) throw new SubjectRefused(claim);
    if (claims.tool !== tool) throw new SubjectRefused("tool");
    const { iat, exp, jti, session, environment, agent, subject } = claims;
    const said = claims.level;
    if (
      !Number.isSafeInteger(iat) || !Number.isSafeInteger(exp) || !isText(jti) || !isText(session) ||
      !isText(environment) || !isText(agent) || !isObject(subject) || !numbersAreExact(subject) || !isLevel(said)
    ) {
      throw new SubjectRefused("form");
    }
    const issued = iat as number;
    const expires = exp as number;
    if (expires <= issued || expires - issued > LIFETIME_S) throw new SubjectRefused("form");
    if (now >= expires) throw new SubjectRefused("expired");
    if (issued > now + CLOCK_DIFFERENCE_S) throw new SubjectRefused("not_yet");
    if (this.#accept === "verified" && said !== "verified") throw new SubjectRefused("level");
    // Last: only a statement that is good in every other way is used up. Nothing waits between the look and the note.
    for (const [old, until] of this.#seen) if (until <= now) this.#seen.delete(old);
    if (this.#seen.has(jti)) throw new SubjectRefused("used");
    this.#seen.set(jti, expires);
    if (this.#firstUse && (await this.#firstUse(jti, expires)) !== true) throw new SubjectRefused("used");
    return { subject, level: said, session, environment, agent };
  }

  /** The claims, if a listed key signed them. */
  async #signed(statement: unknown): Promise<Json> {
    if (typeof statement !== "string" || statement.length > MAX_STATEMENT) throw new SubjectRefused("form");
    const parts = statement.split(".");
    const [head, body, signature] = parts.map(decode);
    if (parts.length !== 3 || !head || !body || !signature || signature.length !== 64) throw new SubjectRefused("form");
    const header = object(head);
    // Nothing but these three: a header that brings its own key, or an address of one, is not read.
    if (
      !header || Object.keys(header).sort().join() !== "alg,kid,typ" || header.alg !== "ES256" ||
      header.typ !== SUBJECT || typeof header.kid !== "string"
    ) {
      throw new SubjectRefused("header");
    }
    const key = await this.#key(header.kid);
    const { subtle } = await webCrypto();
    const signed = new TextEncoder().encode(`${parts[0]}.${parts[1]}`);
    if (!(await subtle.verify(ES256, key, signature, signed))) throw new SubjectRefused("signature");
    const claims = object(body);
    if (!claims) throw new SubjectRefused("form");
    return claims;
  }

  async #key(kid: string): Promise<CryptoKey> {
    // A key that is known never waits for a fetch: anybody can send a statement with an unknown one.
    let key = this.#keys?.get(kid);
    if (!key) {
      const due = typeof this.#source === "function" && this.#clock() - this.#fetchedAt >= REFETCH_S;
      if (!this.#loading && (!this.#keys || due)) {
        this.#loading = this.#load().finally(() => {
          this.#loading = undefined;
        });
      }
      key = (await this.#loading)?.get(kid);
    }
    if (!key) throw new SubjectRefused("unknown_key");
    return key;
  }

  /** After a failure the keys known so far stay, and the next call that misses one tries again. */
  async #load(): Promise<Map<string, CryptoKey>> {
    const source = this.#source;
    const startedAt = this.#clock();
    const keys = await readKeys(typeof source === "function" ? await source() : source);
    this.#keys = keys;
    this.#fetchedAt = startedAt;
    return keys;
  }
}

const isText = (value: unknown): value is string => typeof value === "string" && value !== "";

interface PublicKey {
  kid: string;
  x: string;
  y: string;
}

/** The P-256 keys of a JWKS. Others are left out: a statement that names one is refused. */
function listed(document: SubjectKeys): PublicKey[] {
  if (!isObject(document) || !Array.isArray(document.keys)) {
    throw new TypeError("keys must be { keys: [...] }, as the deployment answers");
  }
  const found: PublicKey[] = [];
  for (const entry of document.keys as unknown[]) {
    if (!isObject(entry) || entry.kty !== "EC" || entry.crv !== "P-256" || typeof entry.kid !== "string") continue;
    if (decode(entry.x)?.length !== 32 || decode(entry.y)?.length !== 32) continue;
    found.push({ kid: entry.kid, x: entry.x as string, y: entry.y as string });
  }
  return found;
}

async function readKeys(document: SubjectKeys): Promise<Map<string, CryptoKey>> {
  const { subtle } = await webCrypto();
  const found = new Map<string, CryptoKey>();
  for (const { kid, x, y } of listed(document)) {
    try {
      found.set(kid, await subtle.importKey("jwk", { kty: "EC", crv: "P-256", x, y }, P256, false, ["verify"]));
    } catch {
      continue; // not a point of the curve
    }
  }
  return found;
}

/** The public keys that this deployment signs with. No sign-in is needed. Fetch them over https only. */
export async function fetchSubjectKeys(issuer: string, options: { fetch?: typeof fetch } = {}): Promise<SubjectKeys> {
  const answer = await (options.fetch ?? fetch)(address(issuer, "issuer") + SUBJECT_KEYS_PATH, {
    redirect: "error",
    signal: AbortSignal.timeout(10_000),
  });
  if (!answer.ok) throw new Error(`the deployment answered ${answer.status} for its subject keys`);
  return (await answer.json()) as SubjectKeys;
}
