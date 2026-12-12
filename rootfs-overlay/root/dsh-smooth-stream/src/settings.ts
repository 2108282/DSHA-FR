/**
 * User-owned settings for the smooth-stream plugin, exposed to the Host
 * settings service and edited from the Web Settings "plugin configuration"
 * page. This is the runtime-editable complement to {@link StreamConfig}: that
 * contract is composed at load and bridged once through the boot global, while
 * these preferences live in the durable user-settings document and take effect
 * live.
 */

/** Settings namespace registered by the Host and served through the plugin RPC. */
export const STREAM_SETTINGS_NS = 'smooth-stream'

/** Runtime knobs selected by the independent physical-tuning switch. */
export interface StreamDebugTuning {
  /** Multiplier applied to the reveal cadence (1 = preset default). */
  revealScale: number
  /** Multiplier for backlog pressure in the adaptive reveal queue. */
  queuePressure: number
  /** Upper bound for reveal cadence, in characters per second. */
  maxRevealCps: number
  /** Micro-step limit per frame to prevent bursting, in characters per frame. */
  cadenceClamp: number
  /** Maximum frame interval credited to session text reveal, in ms. */
  maxFrameDeltaMs: number
  /** Spring stiffness used by the conversation follower. */
  springStiffness: number
  /** Spring damping used by the conversation follower. */
  springDamping: number
  /** Spring mass used by the conversation follower. */
  springMass: number
  /** Predictive runway before the fixed conversation chrome, in pixels. */
  runwayPx: number
  /** Response time for opening/closing the predictive runway, in ms. */
  reserveResponseMs: number
  /** Lowest reveal multiplier when visual lag fills the safe paint room. */
  backpressureMinScale: number
}

/** Values shown by the diagnostics panel and used by its reset action. */
export const DEFAULT_STREAM_DEBUG_TUNING: StreamDebugTuning = {
  revealScale: 0.95,
  queuePressure: 1.2,
  maxRevealCps: 330,
  cadenceClamp: 16,
  maxFrameDeltaMs: 120,
  springStiffness: 90,
  springDamping: 50,
  springMass: 1.2,
  runwayPx: 0,
  reserveResponseMs: 330,
  backpressureMinScale: 1,
}

/** Production behavior retained while optional physical tuning is disabled. */
export const DEFAULT_STREAM_PRODUCTION_TUNING: StreamDebugTuning = {
  revealScale: 1,
  queuePressure: 0.85,
  maxRevealCps: 600,
  cadenceClamp: 4,
  maxFrameDeltaMs: 120,
  springStiffness: 130,
  springDamping: 24,
  springMass: 1,
  runwayPx: 72,
  reserveResponseMs: 180,
  backpressureMinScale: 0.55,
}

/**
 * How the typewriter reveal responds to the OS reduced-motion preference.
 * Credit: three-state design proposed by @Zn-Dk in #21/#22.
 */
export type StreamMotionPreference =
  /** Follow the OS preference: reduced-motion users get raw text (accessibility first). */
  | 'auto'
  /** Always run the smoothing engine, ignoring the OS preference. */
  | 'force-smooth'
  /** Always render raw text, ignoring the OS preference. */
  | 'force-reduced'

/**
 * Preferences a user may set. Deliberately separate from {@link StreamConfig}
 * because the two change at different times: composition-time values go
 * through the boot global, a live UI edit goes through the protected plugin RPC.
 */
export interface StreamSettings {
  /**
   * Whether this plugin replaces and wraps Harness conversation renderers.
   * Off returns all rendering ownership to the built-in UI.
   */
  enabled: boolean
  /**
   * Whether this plugin also takes over conversation bottom-follow. Off leaves
   * scroll ownership to the Harness; text reveal still runs.
   */
  controlScroll: boolean
  /**
   * How the reveal honors the OS reduced-motion preference. `auto` preserves
   * the accessibility-first default; `force-smooth` keeps the engine on
   * machines where a system-wide reduce-motion switch (performance tooling,
   * RDP sessions, forced browser flags) would otherwise bypass it silently.
   */
  motionPreference: StreamMotionPreference
  /**
   * Whether a reasoning ("Think") block auto-expands while it is the
   * streaming tail. Off keeps the block collapsed — the user can still open
   * it by hand — and stops the running state from re-owning the disclosure.
   */
  thinkAutoExpand: boolean
  /**
   * Fast fold acceleration: detaches collapsed tool process nodes from the layout
   * tree using display: none, eliminating streaming reflow lag in long conversations.
   */
  fastFold: boolean
  /**
   * Fast pipeline dispatch: bypasses DSH 3-frame nested rAF bottleneck,
   * restoring true 60/120fps streaming animation without lag.
   */
  fastPipeline: boolean
  /** Whether text followed by a tool call keeps streaming instead of closing immediately. */
  keepStreamOnToolCall: boolean
  /** Whether the live renderer diagnostics panel is enabled. */
  debugEnabled: boolean
  /** Apply saved physical parameters independently of HUD diagnostics. */
  debugTuningEnabled: boolean
  /** Values edited by the diagnostics panel. */
  debugTuning: StreamDebugTuning
}

/** Defaults shared by the Host schema and the client-side fallback. */
export const DEFAULT_STREAM_SETTINGS: StreamSettings = {
  enabled: true,
  controlScroll: true,
  motionPreference: 'force-smooth',
  thinkAutoExpand: true,
  fastFold: true,
  fastPipeline: true,
  keepStreamOnToolCall: true,
  debugEnabled: false,
  debugTuningEnabled: false,
  debugTuning: DEFAULT_STREAM_DEBUG_TUNING,
}
