/**
 * The skills registry (`/v1/skills`) in the shape of Langfuse's Skills API.
 *
 * `get` picks a version the way Langfuse does: `version` that number, `label` the
 * version carrying it (`"latest"` is the newest), neither the version labelled
 * `"production"`. A missing label rejects with `NotFoundError`; there is no fallback.
 * `name` is the skill's Langfuse name, its install folder, or `"<repository>/<name>"`.
 *
 * When Langfuse sync is on, every version and label here is mirrored to the
 * workspace's Langfuse project with the same version numbers.
 */

import { NotFoundError } from "../errors.js";
import type { Transport } from "../http.js";

const BASE = "/v1/skills";
const p = (s: string) => encodeURIComponent(s);

export interface SkillVersionResolved {
  id: string;
  skill_id: string;
  name: string;
  repository: string;
  langfuse_name: string;
  ref: string;
  description: string;
  version: number;
  labels: string[];
  skill_md?: string | null;
  files: Array<{ path: string; content?: string }>;
  origin: "forgebench" | "langfuse" | string;
}

export interface SkillVersionLabels {
  id: string;
  version: number;
  labels: string[];
  created_at: string;
  langfuse_synced_at?: string | null;
}

export interface GetSkillOptions {
  label?: string;
  version?: number;
  includeContent?: boolean;
}

export interface CreateSkillVersionOptions {
  /** A body, or a whole SKILL.md (its frontmatter is dropped; its description used if none is given). */
  skillMd: string;
  description?: string;
  /** Where a new skill is created. Default `"default"`. */
  repository?: string;
}

/** `[body, description]` of a SKILL.md: the text below its frontmatter, and the frontmatter's description. */
export function splitSkillMd(skillMd: string): [string, string | undefined] {
  const text = skillMd ?? "";
  if (!text.startsWith("---")) return [text.trim(), undefined];
  const end = text.indexOf("\n---", 3);
  if (end === -1) return [text.trim(), undefined];
  let description: string | undefined;
  for (const line of text.slice(3, end).split(/\r?\n/)) {
    const i = line.indexOf(":");
    if (i === -1 || line.slice(0, i).trim() !== "description") continue;
    const raw = line.slice(i + 1).trim();
    if (!raw) continue;
    try {
      description = raw.startsWith('"') ? JSON.parse(raw) : raw.replace(/^'|'$/g, "");
    } catch {
      description = raw;
    }
  }
  return [text.slice(end + 4).trim(), description];
}

/**
 * Call metadata naming the skills that shaped a call, in Langfuse's `skills_available`
 * shape: `metadata: { ...skillsAvailable(skill) }`. A `get` result can be passed as is
 * (its `langfuse_name` is used). The gateway puts it on the call's Langfuse span.
 */
export function skillsAvailable(
  ...skills: Array<{ name?: string; langfuse_name?: string; version?: number | null }>
): { skills_available: Array<{ name: string; version?: number }> } {
  const items: Array<{ name: string; version?: number }> = [];
  for (const s of skills) {
    const name = s.langfuse_name ?? s.name;
    if (name) items.push(s.version ? { name, version: Number(s.version) } : { name });
  }
  return { skills_available: items };
}

export class SkillRegistryResource {
  constructor(private readonly transport: Transport) {}

  list(): Promise<Array<Record<string, unknown>>> {
    return this.transport.request(BASE, { method: "GET" });
  }

  get(name: string, opts: GetSkillOptions = {}): Promise<SkillVersionResolved> {
    if (opts.label !== undefined && opts.version !== undefined) {
      return Promise.reject(new Error("pass either label or version, not both"));
    }
    const query: Record<string, string | number> = { name };
    if (opts.label !== undefined) query.label = opts.label;
    if (opts.version !== undefined) query.version = opts.version;
    if (opts.includeContent) query.include_content = "true";
    return this.transport.request<SkillVersionResolved>(`${BASE}/resolve`, { method: "GET", query });
  }

  /** Publish the next version of `name`, creating the skill if it does not exist. */
  async createVersion(name: string, opts: CreateSkillVersionOptions): Promise<SkillVersionResolved> {
    const [body, fmDescription] = splitSkillMd(opts.skillMd);
    const description = opts.description ?? fmDescription;
    let current: SkillVersionResolved;
    try {
      current = await this.get(name, { label: "latest" });
    } catch (err) {
      if (!(err instanceof NotFoundError)) throw err;
      if (!description) throw new Error("a new skill needs a description (option or SKILL.md frontmatter)");
      const created = await this.transport.request<{ name: string; repository: string; install_name?: string | null }>(
        BASE,
        { method: "POST", body: { name, repository: opts.repository ?? "default", description, skill_md: body } },
      );
      return this.get(created.install_name ?? `${created.repository}/${created.name}`, { version: 1 });
    }
    const published = await this.transport.request<{ version: number }>(
      `${BASE}/${p(current.skill_id)}/versions`,
      { method: "POST", body: { skill_md: body, ...(description ? { description } : {}) } },
    );
    return this.get(name, { version: published.version });
  }

  /** Replace `version`'s labels; each moves off any other version. Resolves to the versions that changed. */
  async setLabels(name: string, version: number, labels: string[]): Promise<SkillVersionLabels[]> {
    const current = await this.get(name, { version });
    return this.transport.request<SkillVersionLabels[]>(
      `${BASE}/${p(current.skill_id)}/versions/${Number(version)}/labels`,
      { method: "PUT", body: { labels } },
    );
  }
}
