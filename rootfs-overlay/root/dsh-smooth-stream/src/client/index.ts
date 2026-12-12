import { createElement, type ComponentType } from 'react'
import type { Context as ClientContext } from '@deepseek-ai/cordis'
import type {} from '@deepseek-ai/dsh-client-ui-renderer/client'
import type {} from '@deepseek-ai/dsh-client-locale/client'
// Type-only: the connection and settings slot declarations.
import type { ConnectionHandle } from '@deepseek-ai/dsh-client-connection/client'
import type {} from '@deepseek-ai/dsh-api-session-controller/client'
import type {} from '@deepseek-ai/dsh-client-ui-session/client'
import type {} from '@deepseek-ai/dsh-client-ui-settings/client'
import type {} from '@deepseek-ai/dsh-client-ui-chat/client'
import { useSessionPlayback, SessionPlaybackNode } from './sessionPlaybackReact.tsx'
import { installRendererAdapter } from './rendererAdapter.ts'
import { installFlowPresentationAdapter } from './flowPresentationAdapter.tsx'
import { installConversationPipeline } from './conversationPipeline.ts'
import { installEntryBaselineSource } from './entryBaseline.ts'
import { streamOrderDefinition } from './streamOrder.ts'
import { SmoothStreamCard } from './SmoothStreamCard.tsx'
import { SmoothStreamCardController } from './smooth-stream-card-controller.ts'
import { createSmoothStreamSettingsApi } from './smooth-stream-settings-api.ts'
import { DebugPanel } from './DebugPanel.tsx'
import { debugRuntime } from './debugRuntime.ts'
import { NS as SETTINGS_NS, en, zh } from './locales.ts'
import { DEFAULT_STREAM_CONFIG, STREAM_BOOT_GLOBAL, type StreamConfig } from '../config.ts'
import { DEFAULT_STREAM_SETTINGS, type StreamSettings } from '../settings.ts'

/**
 * Cordis services required by the browser half. Only `slots` is load-bearing
 * for the stream itself; locale and Connection power the configuration card
 * and are wired through `ctx.inject` below so a deployment without them still
 * streams with defaults.
 */
export const inject = ['slots']

const STREAM_MODES: readonly string[] = ['typewriter', 'teleprompter']
const STREAM_PRESETS: readonly string[] = ['realtime', 'balanced', 'silky']
const SKIP_WRAP = new Set(['user', 'steering', 'command-input', 'turn-process'])
const MANAGED_NODE_KINDS = new Set(['assistant-step', 'tool-call', 'context', 'command', 'system-prompt', 'model-retry', 'turn-tail'])

/** React function/class or an exotic component such as memo/forwardRef/lazy. */
function isWrappableComponent(value: unknown): value is ComponentType<any> {
  return typeof value === 'function'
    || (value !== null && typeof value === 'object' && '$$typeof' in value)
}

/**
 * Read the Host-bridged boot config. The inline script is produced by this
 * plugin's Host half from a schema-validated value, so only the structural
 * guarantees that could break between the two halves are re-checked: the
 * global is absent when the client runs without its Host entry (defaults
 * apply), and any present-but-malformed value fails loudly instead of
 * rendering a half-configured view.
 * @returns The resolved configuration for the assistant node view.
 */
function readBootConfig(): StreamConfig {
  const raw = (globalThis as Record<string, unknown>)[STREAM_BOOT_GLOBAL]
  if (raw === undefined) {
    console.info('[dsh-smooth-stream] no host config bridge; using defaults')
    return DEFAULT_STREAM_CONFIG
  }
  if (
    typeof raw !== 'object' || raw === null
    || !STREAM_MODES.includes((raw as StreamConfig).mode)
    || !STREAM_PRESETS.includes((raw as StreamConfig).preset)
    || typeof (raw as StreamConfig).revealCharsPerSec !== 'number'
    || typeof (raw as StreamConfig).scrollSpeedPxPerSec !== 'number'
    || typeof (raw as StreamConfig).maxScrollSpeedPxPerSec !== 'number'
  ) {
    throw new Error(`[dsh-smooth-stream] malformed ${STREAM_BOOT_GLOBAL} boot global: ${JSON.stringify(raw)}`)
  }
  return raw as StreamConfig
}

/**
 * A live settings cell shared by the renderer lifecycle and React views. It
 * starts on the shared defaults and follows the plugin-owned controller once
 * the optional settings services arrive.
 */
class SettingsCell {
  private readonly listeners = new Set<() => void>()
  private card: SmoothStreamCardController | undefined
  private value: StreamSettings = (() => {
    const val = { ...DEFAULT_STREAM_SETTINGS }
    try {
      const saved = typeof localStorage !== 'undefined' ? localStorage.getItem('dsh-smooth-stream:settings') : null
      if (saved) {
        const cached: unknown = JSON.parse(saved)
        if (cached !== null && typeof cached === 'object'
          && typeof (cached as StreamSettings).enabled === 'boolean'
          && typeof (cached as StreamSettings).controlScroll === 'boolean'
          && ['auto', 'force-reduced', 'force-smooth'].includes((cached as StreamSettings).motionPreference)) {
          Object.assign(val, Object.fromEntries(Object.entries(cached).filter(([key]) => key in DEFAULT_STREAM_SETTINGS)))
        }
      }
    } catch {}
    return val
  })()

  /** Re-point the cell at the plugin-owned settings controller. */
  attach(card: SmoothStreamCardController): () => void {
    this.card = card
    this.refresh()
    const unsubscribe = card.subscribe(() => { this.refresh() })
    return () => {
      unsubscribe()
      if (this.card !== card) return
      this.card = undefined
      this.refresh()
    }
  }

  private read(): StreamSettings {
    const snapshot = this.card?.getSnapshot()
    if (snapshot === undefined || snapshot.status !== 'ready') return this.value
    return this.card?.values() ?? this.value
  }

  private refresh(): void {
    const next = this.read()
    if (
      next.enabled === this.value.enabled
      && next.controlScroll === this.value.controlScroll
      && next.motionPreference === this.value.motionPreference
      && next.thinkAutoExpand === this.value.thinkAutoExpand
      && next.fastFold === this.value.fastFold
      && next.fastPipeline === this.value.fastPipeline
      && next.keepStreamOnToolCall === this.value.keepStreamOnToolCall
      && next.debugEnabled === this.value.debugEnabled
      && next.debugTuningEnabled === this.value.debugTuningEnabled
      && next.debugTuning === this.value.debugTuning
    ) return
    this.value = next
    for (const listener of this.listeners) listener()
  }

  /** Retain the last known preference while the optional settings RPC loads. */
  takeoverEnabled(): boolean {
    return this.value.enabled
  }

  readonly getSnapshot = (): StreamSettings => this.value

  readonly subscribe = (listener: () => void): () => void => {
    this.listeners.add(listener)
    return () => { this.listeners.delete(listener) }
  }
}

const FAST_FOLD_STYLE_ID = 'smooth-stream-fast-fold-style'

function ensureFastFoldStyles(): void {
  if (typeof document === 'undefined') return
  if (document.getElementById(FAST_FOLD_STYLE_ID) !== null) return
  const style = document.createElement('style')
  style.id = FAST_FOLD_STYLE_ID
  style.textContent = `
    /* Only committed hidden process rows detach; never interrupt the Host fold clock. */
    html[data-smooth-stream-fast-fold="true"] [data-chat-flow] [data-turn-process-hidden][hidden] {
      display: none !important;
    }
    /* Preserve popovers and wide Markdown: paint containment would clip them. */
    html[data-smooth-stream-fast-fold="true"] [data-smooth-stream-settled="true"] {
      contain: layout style;
    }
  `
  document.head.appendChild(style)
}

function syncFastFold(enabled: boolean): void {
  if (typeof document === 'undefined') return
  ensureFastFoldStyles()
  if (enabled) {
    document.documentElement.setAttribute('data-smooth-stream-fast-fold', 'true')
  } else {
    document.documentElement.removeAttribute('data-smooth-stream-fast-fold')
  }
}

/** Install only the feature-detected, instance-local publishing optimization. */
function healDshConversationPipeline(ctx: ClientContext, settings: SettingsCell): void {
  ctx.inject(['uiConversation'], scopedCtx => installConversationPipeline(
    scopedCtx.uiConversation,
    () => settings.getSnapshot().enabled && settings.getSnapshot().fastPipeline,
  ))
}

/**
 * Register the typewriter renderer after the conversation package declares the
 * keyed Chat node seat. A lower priority shadows the built-in assistant row;
 * every other keyed renderer is wrapped in place so Context, commands, Tool
 * cards, retries, and workflow runs share one extensible follow boundary. The
 * Host-bridged configuration
 * selects the render direction, smoothing preset, and glide speed; the
 * plugin-owned settings RPC supplies the live auto-expand preference when the
 * settings surface is composed.
 * @param ctx - Browser context carrying the shared slot registry.
 */
export function apply(ctx: ClientContext): void {
  const config = readBootConfig()
  const settings = new SettingsCell()
  const syncStyles = (): void => { syncFastFold(settings.getSnapshot().enabled && settings.getSnapshot().fastFold) }
  syncStyles()
  const offStyles = settings.subscribe(syncStyles)
  ctx.effect(() => () => {
    offStyles()
    document.documentElement.removeAttribute('data-smooth-stream-fast-fold')
    document.getElementById(FAST_FOLD_STYLE_ID)?.remove()
  })
  healDshConversationPipeline(ctx, settings)
  ctx.inject(['sessions'], scopedCtx => installEntryBaselineSource(scopedCtx.sessions))
  ctx.inject(['uiConversation'], scopedCtx => scopedCtx.uiConversation.events.register(streamOrderDefinition()))
  // The card talks to the plugin-owned loopback RPC, so the core settings
  // namespace allowlist cannot make it disappear. The stream still applies
  // with defaults when the optional Settings UI or Connection is absent.
  ctx.inject(['slots', 'locale', 'connection'], (settingsCtx) => {
    const card = new SmoothStreamCardController(
      // The shared Context augmentation also carries the Host-side Connection
      // shape. This browser entry runs after the client provider installs its
      // handle, so narrow through unknown to its client contract here.
      createSmoothStreamSettingsApi(settingsCtx.get('connection') as unknown as ConnectionHandle),
    )
    const detachSettings = settings.attach(card)
    const syncDebug = (): void => {
      const snapshot = card.getSnapshot()
      debugRuntime.syncSettings({
        available: snapshot.debugAvailable,
        enabled: snapshot.debugEnabled,
        tuningEnabled: snapshot.debugTuningEnabled,
        writable: snapshot.writable && !snapshot.saving,
        dirty: snapshot.dirty,
        status: snapshot.status,
        tuning: snapshot.debugTuning,
      })
    }
    const detachBinding = debugRuntime.bindSettings({
      edit: patch => { card.inject().edit(patch) },
      save: () => { card.inject().save() },
      discard: () => { card.inject().discard() },
    })
    const detachDebug = card.subscribe(syncDebug)
    syncDebug()
    card.start()
    settingsCtx.effect(() => settingsCtx.locale.register(SETTINGS_NS, { zh, en }), 'dsh-smooth-stream: settings dictionaries')
    const t = settingsCtx.locale.bind(SETTINGS_NS)

    const SmoothStreamSectionView = (props: any) => {
      const translate: (key: keyof typeof en) => string = typeof props.t === 'function' ? props.t : t
      return createElement(
        'div',
        { style: { width: '100%', maxWidth: '760px', minHeight: '240px', display: 'flex', flexDirection: 'column', gap: '16px', padding: '4px 0 24px 0' } },
        createElement('h2', { style: { margin: 0, fontSize: '18px', fontWeight: 600 } }, translate('title')),
        createElement('p', { style: { color: 'var(--dsw-alias-label-tertiary)', margin: 0, fontSize: '13px' } }, translate('description')),
        createElement('ul', { style: { listStyle: 'none', padding: 0, margin: 0, display: 'flex', flexDirection: 'column' } }, createElement(SmoothStreamCard as any, { ...props, cardController: card, defaultOpen: true })),
      )
    }

    // 1. 注册为全局设置左侧一级菜单「平滑流式」
    settingsCtx.slots.inject('settings.section', () => settingsCtx.slots.register({
      name: 'settings.section',
      id: 'smooth-stream',
      order: 25,
      label: () => t('title'),
      locale: SETTINGS_NS,
      inject: () => card.inject(),
    }, SmoothStreamSectionView))

    settingsCtx.slots.inject('conversation.session.header.utilities', () => settingsCtx.slots.register({
      name: 'conversation.session.header.utilities',
      id: 'smooth-stream-debug',
      order: 40,
      locale: SETTINGS_NS,
      inject: () => debugRuntime.panelFace(),
    }, DebugPanel))
    return () => {
      card.stop()
      detachDebug()
      detachSettings()
      detachBinding()
    }
  })

  ctx.slots.inject('conversation.chat.flow', () => installFlowPresentationAdapter(ctx, settings,
    (key, component) => MANAGED_NODE_KINDS.has(key) && !SKIP_WRAP.has(key) && isWrappableComponent(component), config.preset))

  ctx.slots.inject('conversation.chat.node', () => installRendererAdapter(ctx, (key, original) => {
    if (!MANAGED_NODE_KINDS.has(key) || SKIP_WRAP.has(key) || !isWrappableComponent(original)) return original
    const Inner = original
    return function SmoothStreamRendererAdapter(props: Record<string, unknown>) {
      const playback = useSessionPlayback()
      if (playback === null) return createElement(Inner, props)
      return createElement(SessionPlaybackNode, { Inner, owner: props })
    }
  }))
}
