/**
 * @seedlinglabs/forgebench-sdk — Official TypeScript client for the
 * Forgebench control plane.
 *
 * Typed access to the governed chokepoint (chat), agents, runs, deployments,
 * keys, and governance views (audit + metering). Runtime-agnostic: built on
 * the platform `fetch`, runs on Node >=18, Deno, browsers, and edge runtimes.
 */

export { Forgebench } from "./client.js";
export type { ForgebenchOptions } from "./client.js";

// Trace correlation helper.
export { newTraceId, validateTraceId, MAX_TRACE_ID_LENGTH, voiceHeaders, TURN_HEADER } from "./trace.js";

// Tracing: record your agent's own steps as one nested trace.
export {
  observe,
  startActiveObservation,
  startObservation,
  updateActiveObservation,
  updateActiveTrace,
  getActiveTraceId,
  getActiveObservationId,
  createTraceId,
  Observation,
} from "./tracing/index.js";
export type {
  ObservationType,
  ObservationLevel,
  ObservationUpdate,
  TraceUpdate,
  ObserveOptions,
  StartOptions,
  TracingOptions,
} from "./tracing/index.js";
export { VERSION } from "./version.js";

// Governed skills for agents running on your own servers.
export {
  SkillsHook,
  verifyWebhook,
  SkillsUnavailableError,
  WebhookVerificationError,
  SKILLS_HEADER,
  SIGNATURE_HEADER,
} from "./skills.js";
export type { Skill, SkillManifest, SkillsHookOptions, HookMessage } from "./skills.js";

// Who the end user of an agent's chat is: signed in your backend, checked in your tool server.
export {
  ChatSigner,
  SubjectCheck,
  SubjectRefused,
  fetchSubjectKeys,
  SUBJECT_META_KEY,
} from "./agent-identity.js";
export type {
  ChatSignerOptions,
  IdentityLevel,
  Opening,
  Subject,
  SubjectCheckOptions,
  SubjectKeys,
  SubjectRefusal,
} from "./agent-identity.js";

// Streaming/transport helpers (advanced use).
export { parseSSE, IDEMPOTENCY_KEY_HEADER } from "./http.js";
export type { Transport, TransportOptions, RequestOptions } from "./http.js";

// Resource classes (for typing / advanced composition).
export { ChatResource, promptRef, PARENT_CALL_HEADER, PARENT_OBSERVATION_HEADER, TRACE_ID_HEADER } from "./resources/chat.js";
export type { ChatCallOptions, ChatStream } from "./resources/chat.js";
export type { PromptRef } from "./types.js";
export type { ToolExecutor } from "./resources/agent-tools.js";
export { AgentsResource, messageParts, messageText, artifactText } from "./resources/agents.js";
export type { CallOptions, TaskHandler, ReplyBuilder } from "./resources/agents.js";
export { EnvironmentsResource } from "./resources/environments.js";
export { SkillRegistryResource, skillsAvailable, splitSkillMd } from "./resources/skillRegistry.js";
export type { SkillVersionResolved, SkillVersionLabels, GetSkillOptions, CreateSkillVersionOptions } from "./resources/skillRegistry.js";
export { WorkflowsResource, Workflow, WorkflowRun, WorkflowStep } from "./resources/workflows.js";
export type { StepCallOptions } from "./resources/workflows.js";
export { RunsResource } from "./resources/runs.js";
export { KeysResource } from "./resources/keys.js";
export { DeploymentsResource } from "./resources/deployments.js";
export { AuditResource, MeteringResource } from "./resources/governance.js";
export { AgentToolsResource } from "./resources/agent-tools.js";
export {
  AudioResource,
  TranscriptionsResource,
  SpeechResource,
  SESSION_HEADER,
  AUDIO_TRACE_ID_HEADER,
} from "./resources/audio.js";
export type { AudioCallOptions } from "./resources/audio.js";
export {
  VoiceResource,
  VoicePolicyResource,
  VoiceAssetsResource,
  VoiceConsentsResource,
} from "./resources/voice.js";

// Error hierarchy.
export {
  ForgebenchError,
  ForgebenchConnectionError,
  ForgebenchStreamError,
  ForgebenchTimeoutError,
  ForgebenchAPIError,
  BadRequestError,
  AuthenticationError,
  PermissionDeniedError,
  WorkspaceOnDataPlaneError,
  BaseUrlRequiredError,
  ControlUrlRequiredError,
  FeatureNotOnDataPlaneError,
  NotFoundError,
  ConflictError,
  BudgetExceededError,
  TokenCapExceededError,
  UnprocessableEntityError,
  RateLimitError,
  InternalServerError,
} from "./errors.js";

// Wire types — the full server contract.
export type * from "./types.js";
