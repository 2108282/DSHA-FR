import {
  createContext, createElement, Fragment, useCallback, useContext, useEffect, useId, useLayoutEffect,
  useMemo, useRef, useState, useSyncExternalStore, type ComponentType, type ReactNode,
} from 'react'
import type { AssistantBlock, ChatConversationViewNode, ChatFlowSlotProps, ChatNode, ChatNodeViewProps } from '@deepseek-ai/dsh-client-ui-chat/client'
import type { ConversationGroupData, GroupSnapshot } from '@deepseek-ai/dsh-client-ui-conversation/client'
import { PRESET_CONFIG, type StreamSmoothingPreset } from './streamPresets.ts'
import type { SettingsSource } from './flowPresentationAdapter.tsx'
import { SessionPlayback, type PlaybackDisplay, type PlaybackSegment } from './sessionPlayback.ts'
import { createEntryBaseline, type EntryBaseline } from './entryBaseline.ts'
import { FollowHost } from './FollowHost.tsx'
import { usePlaybackDomText } from './usePlaybackDomText.ts'
import { observePlaybackLayout } from './playbackLayoutState.ts'
import { reasoningSummary, reasoningPreviewProjection, visibleReasoningText } from './reasoningPlayback.ts'
import { debugRuntime } from './debugRuntime.ts'
import { notifyFollowCommit } from './teleprompterGlide.ts'
import {
  DEFAULT_STREAM_SETTINGS,
  DEFAULT_STREAM_PRODUCTION_TUNING,
  type StreamSettings,
} from '../settings.ts'
import { alignStreamOrder, STREAM_ORDER_DATA_KEY, type StreamOrderData } from './streamOrder.ts'
import css from './SessionPlaybackAssistant.module.css'

type RenderSlot = (name: string, props: Record<string, unknown>, ...args: unknown[]) => ReactNode
type AssistantProps = ChatNodeViewProps<'assistant-step'> & { renderSlot?: RenderSlot }
type NodeProps = { node?: unknown; sessionId?: unknown; groupPart?: string } & Record<string, unknown>
type SourceNode = ChatNode
type NodeReader = { get(key: string): ChatConversationViewNode | undefined }
export type PlaybackGroupReader = (sessionId: string, key: string) => GroupSnapshot<ConversationGroupData<'chat'>> | undefined

function identity(key: string, part?: string): string { return JSON.stringify([key, part ?? '']) }
function sourceIdentity(owner: string, node: SourceNode | undefined): string {
  return typeof node?.key === 'string' ? node.key : owner
}
function segmentId(sourceKey: string, index: number | string): string { return JSON.stringify([sourceKey, index]) }
function summaryId(block: string): string { return `${block}:summary` }
function hasVisibleReasoningBody(display: PlaybackDisplay | undefined): boolean {
  return display?.entered === true && visibleReasoningText(display.text).trim() !== ''
}
interface PlaybackBlockIdentity {
  key: string
  seq: number
  generation: string
  attemptId: string | undefined
  wireIndex: number | undefined
}
interface SourceSegment extends PlaybackSegment { live: boolean }
const EMPTY_SOURCE_IDS: readonly string[] = []
interface AssistantBlockProbe {
  index: number
  kind: string
  phase: string
  placeholder: boolean
  sourceUnits: number
  projectedUnits: number
}
const subscribeDiagnostics = (listener: () => void): (() => void) => debugRuntime.subscribe(listener)
const readDiagnosticActive = (): boolean => debugRuntime.getSnapshot().diagnosticActive

function sameSource(left: SourceSegment, right: SourceSegment): boolean {
  return left.id === right.id && left.text === right.text && left.sealed === right.sealed
    && left.hidden === right.hidden && left.live === right.live && left.generation === right.generation
    && left.baselineChars === right.baselineChars && left.awaitPresentation === right.awaitPresentation
    && left.order.length === right.order.length && left.order.every((value, index) => value === right.order[index])
}
function terminalReason(node: SourceNode | undefined): string | undefined {
  const location = node?.location
  return location?.kind === 'turn' || location?.kind === 'step' ? location.turn.end?.data.reason.kind : undefined
}
/** Tail layout uses end.seq + a synthetic offset; provenance uses the real event. */
function sourceEventSeq(node: SourceNode): number {
  return node.kind === 'turn-tail' ? node.data.seq : node.anchorSeq
}
/** A tool can acquire or replace its visible summary until its result arrives. */
function atomicSealed(node: SourceNode): boolean {
  if (node.kind !== 'tool-call') return true
  const location = node.location
  if (node.visibility === 'hidden'
    || ((location.kind === 'step' || location.kind === 'turn') && location.turn.status === 'closed')
    || (location.kind === 'step' && location.step.status === 'closed')) return true
  const root = node.data.root
  return !('phase' in root && (root.phase === 'preparing' || root.phase === 'start'))
}
function sameAtomicSource(left: SourceNode | undefined, right: SourceNode | undefined): boolean {
  if (left === right) return true
  if (left === undefined || right === undefined || left.kind === 'assistant-step' || right.kind === 'assistant-step') return false
  const a = left.location
  const b = right.location
  return left.key === right.key && left.kind === right.kind && left.anchorSeq === right.anchorSeq
    && atomicSealed(left) === atomicSealed(right)
    && terminalReason(left) === terminalReason(right) && a.kind === b.kind
    && (a.kind !== 'step' || (b.kind === 'step' && a.step.turn === b.step.turn && a.step.step === b.step.step))
}
function blockIds(scope: PlaybackScope, node: SourceNode): string[] {
  // Playback progress belongs to the source block, not to the renderer's
  // current visual partition (reasoning/response/grouped/ungrouped).
  return scope.blocks(node).map(block => segmentId(node.key, block.key))
}

interface PlaybackAdmission { ids: string[]; liveIds: string[] }
function playbackAdmission(scope: PlaybackScope, node: SourceNode | undefined, groupPart?: string): PlaybackAdmission {
  if (node === undefined) return { ids: [], liveIds: [] }
  const reason = terminalReason(node)
  const interrupted = (node.kind === 'assistant-step' && node.data.status === 'interrupted')
    || reason === 'error' || reason === 'aborted' || reason === 'interrupted'
  if (node.kind !== 'assistant-step') {
    const id = segmentId(node.key, -1)
    return { ids: [id], liveIds: !interrupted && scope.baseline.isLiveSeq(sourceEventSeq(node)) ? [id] : [] }
  }

  const identities = scope.blocks(node)
  const ids: string[] = []
  const liveIds: string[] = []
  let earlierLive = false
  for (const [index, block] of node.data.blocks.entries()) {
    if (block.kind === 'tool-call') continue
    if (groupPart === 'reasoning' && block.kind !== 'reasoning') continue
    if (groupPart === 'response' && block.kind === 'reasoning') continue
    const identity = identities[index]!
    const id = segmentId(node.key, identity.key)
    ids.push(id)
    const live = !interrupted && scope.baseline.isAnimatedBlock({ turn: node.data.turn, step: node.data.step,
      attemptId: identity.attemptId, blockIndex: identity.wireIndex, blockSeq: identity.seq })
    if (live || (earlierLive && block.kind !== 'text' && block.kind !== 'reasoning')) liveIds.push(id)
    earlierLive ||= live
  }
  return { ids, liveIds }
}

/** A native history row needs no block identities or playback subscriptions. */
function hasLiveSource(scope: PlaybackScope, value: ChatConversationViewNode | undefined): boolean {
  const node = value as SourceNode | undefined
  if (node === undefined) return false
  return node.kind === 'assistant-step'
    ? scope.baseline.isLiveStep(node.data.turn, node.data.step)
    : scope.baseline.isLiveSeq(sourceEventSeq(node))
}

/** One playback clock belongs to the injected Flow, never to a node renderer. */
export class PlaybackScope {
  readonly revealScale = { current: 1 }
  readonly playback = new SessionPlayback({
    requestFrame: callback => globalThis.requestAnimationFrame(time => {
      this.playback.setRevealScale(this.revealScale.current)
      callback(time)
    }),
  })
  preferences: StreamSettings = DEFAULT_STREAM_SETTINGS
  active = true
  speedCps = 110
  baselineRevision = 0
  readonly animatedOwners = new Set<string>()
  private readonly animations = new Map<string, ReadonlySet<string>>()
  private readonly animatedSegments = new Map<string, number>()
  private readonly tools = new Map<string, SourceNode>()
  private readonly stepTools = new Map<string, Map<string, number>>()
  private readonly stepBoundaries = new Map<string, number>()
  private readonly orders = new Map<string, readonly number[]>()
  private revision = 0
  private readonly listeners = new Set<() => void>()
  private readonly controlListeners = new Map<string, Set<() => void>>()
  private readonly controlRevisions = new Map<string, number>()
  private readonly flags = new Map<string, Map<string, boolean>>()
  private readonly registrations = new Map<string, symbol>()
  private readonly sources = new Map<string, { segments: readonly SourceSegment[]; animate: boolean; ids: readonly string[] }>()
  private readonly sourceListeners = new Map<string, Set<() => void>>()
  private readonly manualReasoning = new Set<string>()
  private readonly blockIdentities = new Map<string, { node: SourceNode; blocks: readonly PlaybackBlockIdentity[] }>()
  constructor(readonly baseline: EntryBaseline) {}
  isAnimated(id: string): boolean { return this.animatedSegments.has(id) }
  cardOrder(owner: string): readonly number[] { return this.orders.get(owner) ?? [] }
  sourceIds(owner: string): readonly string[] { return this.sources.get(owner)?.ids ?? EMPTY_SOURCE_IDS }
  subscribeOwners(owners: readonly string[], listener: () => void): () => void {
    const keys = new Set(owners)
    for (const key of keys) {
      let listeners = this.sourceListeners.get(key)
      if (listeners === undefined) this.sourceListeners.set(key, listeners = new Set())
      listeners.add(listener)
    }
    return () => {
      for (const key of keys) {
        const listeners = this.sourceListeners.get(key)
        listeners?.delete(listener)
        if (listeners?.size === 0) this.sourceListeners.delete(key)
      }
    }
  }
  hasDisclosureState(id: string): boolean { return this.flag(`disclosure-known:${id}`) }
  reasoningCollapsed(id: string): boolean {
    return this.hasDisclosureState(id) ? !this.flag(`expanded:${id}`) : false
  }
  reasoningAutoPlayback(id: string): boolean {
    return this.preferences.thinkAutoExpand && !this.manualReasoning.has(id)
  }
  takeOverReasoning(id: string): void {
    if (this.manualReasoning.has(id)) return
    this.manualReasoning.add(id)
    if (this.manualReasoning.size > 2048) this.manualReasoning.delete(this.manualReasoning.values().next().value!)
    this.publish([`manual:${id}`])
  }
  private setAnimations(owner: string, ids: ReadonlySet<string>): void {
    for (const id of this.animations.get(owner) ?? []) {
      const count = this.animatedSegments.get(id)! - 1
      if (count === 0) this.animatedSegments.delete(id)
      else this.animatedSegments.set(id, count)
    }
    this.animations.set(owner, ids)
    for (const id of ids) this.animatedSegments.set(id, (this.animatedSegments.get(id) ?? 0) + 1)
  }
  blocks(node: SourceNode): readonly PlaybackBlockIdentity[] {
    if (node.kind !== 'assistant-step') return []
    const previous = this.blockIdentities.get(node.key)
    if (previous?.node === node) return previous.blocks
    const metadata = node.location.kind === 'step'
      ? node.location.step.data.get(STREAM_ORDER_DATA_KEY) as StreamOrderData | undefined : undefined
    const aligned = alignStreamOrder(metadata, node.data.blocks, node.data.status)
    const used = new Set<number>()
    const previousBlocks = previous?.node.kind === 'assistant-step' ? previous.node.data.blocks : []
    const blocks = node.data.blocks.map((block, index) => {
      const settled = aligned.attemptId === undefined
        ? this.baseline.settledBlock(node.data.turn, node.data.step, aligned.blockSeqs[index] ?? node.anchorSeq, index, block.kind)
        : undefined
      if (settled !== undefined) return {
        key: `wire:${settled.blockIndex}`, seq: settled.blockSeq!,
        generation: JSON.stringify([settled.attemptId, settled.blockIndex, settled.blockSeq]),
        attemptId: settled.attemptId, wireIndex: settled.blockIndex,
      }
      // The official assembler retires live chunks on durable settlement. Its
      // final node keeps the key but no longer carries the wire/attempt mapping.
      // Retain a matching live block's presentation identity across that handoff.
      if (node.data.status !== 'running' && aligned.attemptId === undefined && previous !== undefined) {
        const matches = (candidate: AssistantBlock) => candidate.kind === block.kind
          && ((block.kind === 'text' || block.kind === 'reasoning')
            ? (candidate.kind === 'text' || candidate.kind === 'reasoning') && block.text.startsWith(candidate.text)
            : candidate === block)
        let prior = !used.has(index) && previousBlocks[index] !== undefined && matches(previousBlocks[index]!) ? index : -1
        if (prior === -1) prior = previousBlocks.findIndex((candidate, candidateIndex) => !used.has(candidateIndex) && matches(candidate))
        const retained = previous.blocks[prior]
        if (retained !== undefined) { used.add(prior); return retained }
      }
      const wire = aligned.blockIndices[index]
      return {
        key: wire === undefined ? `dense:${index}` : `wire:${wire}`,
        seq: aligned.blockSeqs[index] ?? node.anchorSeq,
        generation: JSON.stringify([aligned.attemptId, wire, metadata?.blockSeqs.get(wire ?? -1)]),
        attemptId: aligned.attemptId, wireIndex: wire,
      }
    })
    this.blockIdentities.set(node.key, { node, blocks })
    // Match the playback ledger's bounded retention for paginated history.
    if (this.blockIdentities.size > 2048) this.blockIdentities.delete(this.blockIdentities.keys().next().value!)
    return blocks
  }
  toolBoundary(node: SourceNode): number {
    const key = this.toolControl(node)
    return key === undefined ? Infinity : this.stepBoundary(key)
  }
  toolControl(node: SourceNode | undefined): string | undefined {
    const location = node?.location
    return location?.kind === 'step' ? `tools:${JSON.stringify([location.step.turn, location.step.step])}` : undefined
  }
  private stepBoundary(key: string): number {
    return this.stepBoundaries.get(key) ?? Infinity
  }
  private updateTool(owner: string, node: SourceNode | undefined): void {
    const previous = this.tools.get(owner)
    const next = node?.kind === 'tool-call' ? node : undefined
    if (sameAtomicSource(previous, next)) return
    const keys = new Set([this.toolControl(previous), this.toolControl(next)])
    keys.delete(undefined)
    const before = new Map([...keys].map(key => [key!, this.stepBoundary(key!)]))
    const previousKey = this.toolControl(previous)
    if (previousKey !== undefined) {
      const entries = this.stepTools.get(previousKey)
      entries?.delete(owner)
      if (entries?.size === 0) this.stepTools.delete(previousKey)
    }
    if (next === undefined) this.tools.delete(owner)
    else {
      this.tools.set(owner, next)
      const key = this.toolControl(next)
      if (key !== undefined) {
        let entries = this.stepTools.get(key)
        if (entries === undefined) this.stepTools.set(key, entries = new Map())
        entries.set(owner, next.anchorSeq)
      }
    }
    for (const [key, boundary] of before) {
      // Appending later tools does not rescan their siblings. Recompute only
      // when the current minimum is removed, moved, or changed.
      const nextKey = this.toolControl(next)
      let minimum = boundary
      if (previousKey === key && previous?.anchorSeq === boundary) {
        minimum = Infinity
        for (const seq of this.stepTools.get(key)?.values() ?? []) minimum = Math.min(minimum, seq)
      } else if (nextKey === key && next !== undefined) minimum = Math.min(minimum, next.anchorSeq)
      if (minimum === Infinity) this.stepBoundaries.delete(key)
      else this.stepBoundaries.set(key, minimum)
    }
    const changed = [...before].flatMap(([key, boundary]) => boundary === this.stepBoundary(key) ? [] : [key])
    if (changed.length > 0) this.publish(changed)
  }
  register(owner: string, segments: readonly SourceSegment[], node: SourceNode | undefined): void {
    const sourceKey = sourceIdentity(owner, node)
    if (node?.kind !== 'assistant-step' && segments[0] !== undefined) this.orders.set(owner, segments[0].order)
    this.updateTool(owner, node)
    const reason = terminalReason(node)
    const interrupted = (node?.kind === 'assistant-step' && node.data.status === 'interrupted')
      || reason === 'error' || reason === 'aborted' || reason === 'interrupted'
    const animate = !interrupted && segments.some(segment => segment.live)
    const previous = this.sources.get(owner)
    if (previous?.animate === animate && previous.segments.length === segments.length
      && segments.every((segment, index) => sameSource(segment, previous.segments[index]!))) return
    // Only entries created during this session belong in the reveal ledger.
    // Settled history stays in the native renderer and never needs a code-point
    // array, queue index, or a delayed admission pass.
    const playable = animate ? segments.filter(segment => segment.live) : []
    const ids = playable.map(segment => segment.id)
    const membershipChanged = previous === undefined || ids.length !== previous.ids.length
      || ids.some((id, index) => id !== previous.ids[index])
    this.sources.set(owner, { segments, animate, ids: membershipChanged ? ids : previous.ids })
    const animated = new Set(playable.map(segment => segment.id))
    this.setAnimations(owner, animated)
    if (animated.size > 0) this.animatedOwners.add(sourceKey)
    else this.animatedOwners.delete(sourceKey)
    // Provenance, not running status or a renderer's mount time, admits new playback.
    if (animated.size > 0) this.playback.upsert(owner, playable, true)
    else if (previous?.animate === true) this.playback.remove(owner)
    if (membershipChanged) for (const listener of [...(this.sourceListeners.get(owner) ?? [])]) listener()
  }
  readonly subscribe = (listener: () => void) => { this.listeners.add(listener); return () => { this.listeners.delete(listener) } }
  readonly snapshot = () => this.revision
  subscribeControls(keys: readonly string[], listener: () => void): () => void {
    const unique = new Set(keys)
    for (const key of unique) {
      let listeners = this.controlListeners.get(key)
      if (listeners === undefined) this.controlListeners.set(key, listeners = new Set())
      listeners.add(listener)
    }
    return () => {
      for (const key of unique) {
        const listeners = this.controlListeners.get(key)
        listeners?.delete(listener)
        if (listeners?.size === 0) this.controlListeners.delete(key)
      }
    }
  }
  controlSnapshot(keys: readonly string[]): number {
    return keys.reduce((sum, key) => sum + (this.controlRevisions.get(key) ?? 0), 0)
  }
  flag(key: string): boolean { return [...(this.flags.get(key)?.values() ?? [])].some(Boolean) }
  setFlag(key: string, token: string, value: boolean): () => void {
    const values = this.flags.get(key) ?? new Map<string, boolean>()
    const previous = this.flag(key)
    values.set(token, value)
    this.flags.set(key, values)
    if (previous !== this.flag(key)) this.publish([key])
    return () => {
      const before = this.flag(key)
      values.delete(token)
      if (values.size === 0) this.flags.delete(key)
      if (before !== this.flag(key)) this.publish([key])
    }
  }
  private publish(keys: readonly string[]) {
    this.revision++
    const notified = new Set(this.listeners)
    for (const key of keys) {
      this.controlRevisions.set(key, (this.controlRevisions.get(key) ?? 0) + 1)
      for (const listener of this.controlListeners.get(key) ?? []) notified.add(listener)
    }
    for (const listener of notified) listener()
  }
  retain(owner: string): () => void {
    const token = Symbol(owner)
    this.registrations.set(owner, token)
    return () => {
      // StrictMode reattaches synchronously. Remove only truly departed sources.
      queueMicrotask(() => {
        if (this.registrations.get(owner) !== token) return
        this.registrations.delete(owner)
        this.setAnimations(owner, new Set())
        this.animations.delete(owner)
        this.orders.delete(owner)
        this.sources.delete(owner)
        this.updateTool(owner, undefined)
        this.playback.remove(owner)
        for (const listener of [...(this.sourceListeners.get(owner) ?? [])]) listener()
      })
    }
  }
}

const PlaybackContext = createContext<{ scope: PlaybackScope; active: boolean } | null>(null)
export function useSessionPlayback(): PlaybackScope | null { return useContext(PlaybackContext)?.scope ?? null }

/** Controls affect only their owning row, group, or step, never the entire history. */
function usePlaybackControls(scope: PlaybackScope, keys: readonly string[]): number {
  const shape = JSON.stringify(keys)
  const stable = useMemo(() => keys, [shape])
  const subscribe = useCallback((listener: () => void) => scope.subscribeControls(stable, listener), [scope, stable])
  const read = useCallback(() => scope.controlSnapshot(stable), [scope, stable])
  return useSyncExternalStore(subscribe, read, read)
}

/** Determine closure only from the plugin projection or a durable assistant settlement. */
function sealedBlocks(node: NonNullable<SourceNode>): readonly boolean[] {
  if (node.kind !== 'assistant-step') return []
  if (node.data.status !== 'running') return node.data.blocks.map(() => true)
  const location = node.location
  const reason = location.kind === 'step' || location.kind === 'turn' ? location.turn.end?.data.reason.kind : undefined
  if (reason === 'error' || reason === 'aborted' || reason === 'interrupted') return node.data.blocks.map(() => true)
  const order = location.kind === 'step' ? location.step.data.get(STREAM_ORDER_DATA_KEY) as StreamOrderData | undefined : undefined
  return alignStreamOrder(order, node.data.blocks, node.data.status).sealedBlocks
}

function invisibleSealedText(block: AssistantBlock, sealed: boolean | undefined): boolean {
  return block.kind === 'text' && sealed === true
    && block.text.includes('\u200B') && /^[\s\u200B]*$/u.test(block.text)
}

/** Display copies only: keep source blocks, indexes and native keyed children. */
function staticDisplayBlocks(node: AssistantProps['node']): readonly AssistantBlock[] {
  const sealed = sealedBlocks(node)
  if (!node.data.blocks.some((block, index) => invisibleSealedText(block, sealed[index]))) return node.data.blocks
  return node.data.blocks.map((block, index) => invisibleSealedText(block, sealed[index])
    ? { ...block, text: '' } : block)
}

/** Cold history needs layout cleanup, but no playback ledger or observers. */
function StaticPlaybackAssistant({ Inner, owner, active }: {
  Inner: ComponentType<AssistantProps>; owner: AssistantProps; active: boolean
}) {
  const blocks = useMemo(() => active ? staticDisplayBlocks(owner.node) : owner.node.data.blocks,
    [active, owner.node])
  // Match the native shell policy: a marker alone must not turn a null
  // tool-head-only renderer into a nonempty layout seat, even when disabled.
  const hasShell = owner.node.data.status === 'running' || owner.node.data.status === 'interrupted'
    || blocks.some(block => block.kind !== 'tool-call')
  return createElement(Fragment, null,
    hasShell ? createElement('template', { 'data-session-playback-anchor': '', className: active ? css.projectionAnchor : undefined }) : null,
    createElement(Inner, blocks === owner.node.data.blocks ? owner : {
      ...owner, node: { ...owner.node, data: { ...owner.node.data, blocks } },
    }))
}

function PlaybackNodeSource({ flow, scope, nodeKey, groupPart, order, groupKey, managedKinds }: {
  flow: ChatFlowSlotProps; scope: PlaybackScope; nodeKey: string; groupPart?: string | undefined
  order: readonly number[]; groupKey?: string | undefined; managedKinds: ReadonlySet<string>
}) {
  const selected = useRef<SourceNode | undefined>(undefined)
  const selectSource = useCallback((value: ChatConversationViewNode | undefined) => {
    const next = value as SourceNode | undefined
    if (!sameAtomicSource(selected.current, next)) selected.current = next
    return selected.current
  }, [])
  const node = flow.useChatNode(nodeKey, selectSource)
  const owner = identity(nodeKey, groupPart)
  const admission = playbackAdmission(scope, node, groupPart)
  useLayoutEffect(() => groupKey === undefined ? undefined
    : scope.setFlag(`unmanaged:${groupKey}`, owner, node !== undefined && !managedKinds.has(node.kind)),
  [scope, groupKey, owner, node?.kind, managedKinds])
  // Static history is already rendered by the official row. Keep only the
  // small tool-boundary registry for tool cards; all other static rows bypass
  // registration and the playback ledger entirely.
  if (!scope.active || node === undefined || (admission.liveIds.length === 0 && node.kind !== 'tool-call')) return null
  return createElement(RegisteredPlaybackNodeSource, {
    scope, nodeKey, groupPart, order, groupKey, managedKinds, node, liveIds: admission.liveIds,
  })
}

function RegisteredPlaybackNodeSource({ scope, nodeKey, groupPart, order, groupKey, managedKinds, node, liveIds }: {
  scope: PlaybackScope; nodeKey: string; groupPart?: string | undefined
  order: readonly number[]; groupKey?: string | undefined; managedKinds: ReadonlySet<string>; node: SourceNode
  liveIds: readonly string[]
}) {
  const owner = identity(nodeKey, groupPart)
  const live = useMemo(() => new Set(liveIds), [liveIds])
  const ids = node?.kind === 'assistant-step' ? blockIds(scope, node) : EMPTY_SOURCE_IDS
  const toolControl = node?.kind === 'assistant-step' && !scope.preferences.keepStreamOnToolCall
    ? scope.toolControl(node) : undefined
  const controlRevision = usePlaybackControls(scope, [
    `hidden:${owner}`, `reasoning-hidden:${owner}`,
    ...(groupKey === undefined ? [] : [`group:${groupKey}`]),
    ...(toolControl === undefined ? [] : [toolControl]),
    ...ids.flatMap(id => [`disclosure-known:${id}`, `expanded:${id}`, `manual:${id}`]),
  ])
  const hidden = scope.flag(`hidden:${owner}`) || (groupKey !== undefined && scope.flag(`group:${groupKey}`))
  const shape = order.join(',')
  const segments = useMemo<readonly SourceSegment[]>(() => {
    if (node === undefined || !managedKinds.has(node.kind)) return []
    if (node.kind !== 'assistant-step') {
      const live = scope.baseline.isLiveSeq(sourceEventSeq(node))
      const entry: SourceSegment = { id: segmentId(nodeKey, -1), order: [node.anchorSeq, ...order, 0],
        text: '', sealed: true, hidden, live, ...(live ? {} : { baselineChars: 0 }),
        awaitPresentation: live }
      if (node.kind !== 'tool-call') return [entry]
      // The title's entrance only releases this card's DOM text (order 1).
      // Hold successors behind that text until the tool result has committed;
      // preparing/running cards may still receive their first or final summary.
      return [entry, { id: `${entry.id}:settled`, order: [node.anchorSeq, ...order, 2],
        text: '', sealed: hidden || atomicSealed(node), hidden, live,
        ...(live ? {} : { baselineChars: 0 }) }]
    }
    const sealed = sealedBlocks(node)
    const identities = scope.blocks(node)
    const ids = blockIds(scope, node)
    const toolBoundary = Math.min(scope.toolBoundary(node), ...node.data.blocks.flatMap((block, index) =>
      block.kind === 'tool-call' ? [identities[index]!.seq] : []))
    return node.data.blocks.flatMap((block, index) => {
      if (groupPart === 'reasoning' && block.kind !== 'reasoning') return []
      if (groupPart === 'response' && block.kind === 'reasoning') return []
      if (block.kind === 'tool-call') return []
      const blockIdentity = identities[index]!
      const text = block.kind === 'text' || block.kind === 'reasoning' ? block.text : ''
      const baseline = scope.baseline.readBlock({ turn: node.data.turn, step: node.data.step,
        attemptId: blockIdentity.attemptId, blockIndex: blockIdentity.wireIndex, blockSeq: blockIdentity.seq }, text)
      const id = ids[index]!
      const segmentLive = baseline.animate || live.has(id)
      const generation = JSON.stringify([blockIdentity.generation, baseline.generation])
      const suppressed = hidden || (!scope.preferences.keepStreamOnToolCall
        && blockIdentity.seq <= toolBoundary && toolBoundary !== Infinity)
      const reasoning = block.kind === 'reasoning'
      const reasoningRunning = reasoning && node.data.status === 'running'
        && index === node.data.blocks.length - 1 && sealed[index] !== true
      const collapsed = reasoning && scope.reasoningCollapsed(id)
      // Only plugin-controlled expansion owns paced body text. Keep it eligible
      // while the native disclosure is opening, before its layout flag arrives.
      const autoBody = reasoning && scope.reasoningAutoPlayback(id)
      const body: SourceSegment = { id, order: [blockIdentity.seq, ...order, index, 1],
        generation, live: segmentLive,
        ...(baseline.animate && baseline.initialText !== '' ? { baselineChars: Array.from(baseline.initialText).length } : {}),
        text: reasoning && !autoBody ? '' : text, sealed: (reasoning && !autoBody) || sealed[index] === true,
        hidden: suppressed || (reasoning && (!autoBody || scope.flag(`reasoning-hidden:${owner}`))) }
      if (!reasoning) return [body]
      const summary = reasoningSummary(text, reasoningRunning)
      const initial = reasoningSummary(baseline.initialText, reasoningRunning)
      const baselineChars = segmentLive && baseline.animate
        ? initial.paragraph === summary.paragraph ? Array.from(initial.text).length : 0
        : undefined
      return [{ id: summaryId(id), order: [blockIdentity.seq, ...order, index, 0],
        generation: JSON.stringify([generation, summary.paragraph]), live: segmentLive,
        ...(baselineChars !== undefined && baselineChars > 0 ? { baselineChars } : {}),
        text: summary.text, sealed: true,
        hidden: suppressed || !reasoningRunning || autoBody
          || (scope.hasDisclosureState(id) && !collapsed) || scope.flag(`reasoning-hidden:${owner}`) }, body]
    })
  }, [node, owner, shape, controlRevision, hidden, groupPart, managedKinds, scope,
    scope.preferences.thinkAutoExpand, scope.preferences.keepStreamOnToolCall, scope.baselineRevision, live])
  // A Suspense hide detaches layout effects without unmounting this source or
  // rerunning its passive registration. Keep both on the same lifetime.
  useEffect(() => scope.retain(owner), [scope, owner])
  useEffect(() => { scope.register(owner, segments, node) }, [scope, owner, segments, node])
  return null
}

function PlaybackGroupSource({ flow, scope, groupKey, order, managedKinds, builder }: {
  flow: ChatFlowSlotProps; scope: PlaybackScope; groupKey: Parameters<ChatFlowSlotProps['useChatGroup']>[0]
  order: readonly number[]; managedKinds: ReadonlySet<string>; builder: NodeReader | undefined
}) {
  const group = flow.useChatGroup(groupKey, value => value)
  return createElement(Fragment, null, ...group?.members.flatMap((member, index) => {
    if (!hasLiveSource(scope, builder?.get(member.key))) return []
    return [createElement(PlaybackNodeSource, {
      key: identity(member.key, member.groupPart), flow, scope, nodeKey: member.key, groupPart: member.groupPart,
      order: [...order, index], groupKey: String(groupKey), managedKinds,
    })]
  }) ?? [])
}

/** Original Hooks own disclosures and search/focus; observe only the refs they hand us. */
function useVisibilityHook(original: ChatFlowSlotProps['useGroupAction'], scope: PlaybackScope, active: boolean): ChatFlowSlotProps['useGroupAction'] {
  return useMemo(() => function usePlaybackVisibility(hidden, reveal) {
    const ref = original(hidden, reveal)
    const token = useId()
    useLayoutEffect(() => {
      if (!active) return
      const element = ref.current
      if (element === null) return
      const group = element.hasAttribute('data-chat-group-key') ? element
        : element.hasAttribute('data-step-process-body') ? element.closest<HTMLElement>('[data-chat-group-key]') : null
      if (group !== null) return scope.setFlag(`group:${group.dataset.chatGroupKey}`, token, hidden)
      const seat = element.closest<HTMLElement>('[data-chat-node-key]')
      if (seat?.dataset.chatNodeKey !== undefined) {
        const owner = identity(seat.dataset.chatNodeKey, seat.dataset.chatGroupPart)
        return scope.setFlag(`${element === seat ? 'hidden' : 'reasoning-hidden'}:${owner}`, token, hidden)
      }
    }, [active, hidden, ref, token])
    return ref
  }, [original, scope, active])
}

export function SessionPlaybackFlow({ Inner, props, settings, managedNodeKinds, preset = 'balanced', readGroup }: {
  Inner: ComponentType<ChatFlowSlotProps>; props: ChatFlowSlotProps; settings: SettingsSource; managedNodeKinds: ReadonlySet<string>
  preset?: StreamSmoothingPreset; readGroup?: PlaybackGroupReader | undefined
}) {
  const preferences = useSyncExternalStore(settings.subscribe, settings.getSnapshot, settings.getSnapshot)
  const takeover = useCallback(() => settings.takeoverEnabled?.() ?? true, [settings])
  const ready = useSyncExternalStore(settings.subscribe, takeover, takeover)
  const [reduced, setReduced] = useState(() => typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches)
  useEffect(() => {
    if (typeof matchMedia !== 'function') return
    const query = matchMedia('(prefers-reduced-motion: reduce)')
    const update = () => setReduced(query.matches)
    query.addEventListener('change', update)
    return () => query.removeEventListener('change', update)
  }, [])
  const active = ready && preferences.enabled && preferences.motionPreference !== 'force-reduced'
    && !(preferences.motionPreference === 'auto' && reduced)
  return createElement(ActiveSessionPlaybackFlow, { Inner, props, settings, managedNodeKinds, preset, active, readGroup })
}

function ActiveSessionPlaybackFlow({ Inner, props, settings, managedNodeKinds, preset, active, readGroup }: {
  Inner: ComponentType<ChatFlowSlotProps>; props: ChatFlowSlotProps; settings: SettingsSource; managedNodeKinds: ReadonlySet<string>
  preset: StreamSmoothingPreset; active: boolean; readGroup?: PlaybackGroupReader | undefined
}) {
  // A replaced builder is a synchronized window of the same session, not a
  // new playback owner. Session switches alone create a new presentation ledger.
  const builder = props.useChat(snapshot => snapshot.nodes)
  return createElement(SessionPlaybackFlowScope, { key: String(props.sessionId), Inner, props, settings,
    managedNodeKinds, builder, preset, active, readGroup })
}

function SessionPlaybackFlowScope({ Inner, props, settings, managedNodeKinds, builder, preset, active, readGroup }: {
  Inner: ComponentType<ChatFlowSlotProps>; props: ChatFlowSlotProps; settings: SettingsSource
  managedNodeKinds: ReadonlySet<string>; builder: NodeReader | undefined; preset: StreamSmoothingPreset; active: boolean
  readGroup?: PlaybackGroupReader | undefined
}) {
  const preferences = useSyncExternalStore(settings.subscribe, settings.getSnapshot, settings.getSnapshot)
  const runtimeTuning = useSyncExternalStore(debugRuntime.subscribe, debugRuntime.activeTuning, debugRuntime.activeTuning)
  const tuning = debugRuntime.getSnapshot().available ? runtimeTuning
    : preferences.debugTuningEnabled ? preferences.debugTuning : DEFAULT_STREAM_PRODUCTION_TUNING
  // The event baseline is session-scoped. Active transitions freeze provenance
  // in place rather than rebuilding it from the whole loaded event window.
  const baseline = useMemo(() => createEntryBaseline(String(props.sessionId)), [])
  const scope = useMemo(() => new PlaybackScope(baseline), [baseline])
  const layoutAnchor = useRef<HTMLElement>(null)
  useLayoutEffect(() => {
    const flow = layoutAnchor.current?.parentElement
    if (!active || flow?.getAttribute('data-slot') !== 'conversation.chat.flow') return
    flow.classList.add(css.flowScope!)
    const stop = observePlaybackLayout(flow, {
      projectionAnchor: css.projectionAnchor!, atomicHost: css.atomicHost!,
    })
    return () => { stop(); flow.classList.remove(css.flowScope!) }
  }, [active])
  scope.baselineRevision = useSyncExternalStore(baseline.subscribe, baseline.getSnapshot, baseline.getSnapshot)
  scope.preferences = preferences
  scope.active = active
  const lifetime = useRef(0)
  useLayoutEffect(() => {
    baseline.setPlaybackActive(active)
    scope.speedCps = PRESET_CONFIG[preset].defaultCps * tuning.revealScale
    scope.playback.configure({ charsPerSecond: PRESET_CONFIG[preset].defaultCps, tuning })
    scope.playback.setEnabled(active)
  }, [scope, baseline, active, preset, tuning])
  useEffect(() => {
    // Android WebView may retain a requestAnimationFrame handle while the
    // renderer is backgrounded but drop the callback itself.  The playback
    // engine must be explicitly re-armed when the page/native surface returns.
    const wake = (): void => { scope.playback.wake() }
    const onVisibility = (): void => {
      if (typeof document === 'undefined' || document.visibilityState !== 'hidden') wake()
    }
    if (typeof window !== 'undefined') {
      window.addEventListener('dsha:foreground', wake)
      window.addEventListener('pageshow', wake)
      window.addEventListener('focus', wake)
    }
    if (typeof document !== 'undefined') document.addEventListener('visibilitychange', onVisibility)
    return () => {
      if (typeof window !== 'undefined') {
        window.removeEventListener('dsha:foreground', wake)
        window.removeEventListener('pageshow', wake)
        window.removeEventListener('focus', wake)
      }
      if (typeof document !== 'undefined') document.removeEventListener('visibilitychange', onVisibility)
    }
  }, [scope])
  // Suspense hiding cleans up layout effects but retains this scope. Only a
  // passive lifetime cleanup may dispose it; the generation guards StrictMode.
  useEffect(() => {
    const generation = ++lifetime.current
    return () => {
      queueMicrotask(() => {
        if (lifetime.current === generation) { scope.playback.dispose(); baseline.dispose() }
      })
    }
  }, [scope, baseline])
  const useGroupAction = useVisibilityHook(props.useGroupAction, scope, active)
  const useChatGroup = useMemo(() => function usePlaybackGroup(key: Parameters<ChatFlowSlotProps['useChatGroup']>[0], selector?: (value: unknown) => unknown) {
    const group = props.useChatGroup(key, value => value)
    usePlaybackControls(scope, [`unmanaged:${key}`])
    const admitted = useRef({ key, entered: false })
    if (admitted.current.key !== key) admitted.current = { key, entered: false }
    const subscription = useRef<(() => void) | undefined>(undefined)
    const read = useCallback(() => !active || admitted.current.entered || group?.members.length === 0 || scope.flag(`unmanaged:${key}`) || (group?.members.some(member => {
      const node = builder === undefined ? undefined : (builder as { get(key: string): SourceNode | undefined }).get(member.key)
      if (node === undefined) return false
      if (!managedNodeKinds.has(node.kind)) return true
      if (!hasLiveSource(scope, node) && (node.kind !== 'assistant-step'
        || node.data.blocks.some(block => block.kind !== 'tool-call'
          && (member.groupPart !== 'reasoning' || block.kind === 'reasoning')
          && (member.groupPart !== 'response' || block.kind !== 'reasoning')))) return true
      const admission = playbackAdmission(scope, node, member.groupPart)
      if (admission.ids.length === 0) return false
      // Static members were historically entered on their first queue insert.
      // They are native now, so admit them without manufacturing queue state.
      if (admission.liveIds.length < admission.ids.length) return true
      const allIds = node.kind === 'assistant-step' ? blockIds(scope, node) : EMPTY_SOURCE_IDS
      const reasoningIds = node.kind === 'assistant-step'
        ? new Map(node.data.blocks.flatMap((block, index) => block.kind === 'reasoning' ? [[allIds[index]!, block.text] as const] : []))
        : new Map<string, string>()
      return admission.liveIds.some(id => {
        const display = scope.playback.read(id)
        const reasoning = reasoningIds.get(id)
        if (reasoning === undefined) return display.entered
        if (scope.reasoningAutoPlayback(id)) return hasVisibleReasoningBody(display)
        // Hidden metadata can be consumed without producing a native row.
        return visibleReasoningText(reasoning).trim() !== ''
          && (display.entered || scope.playback.read(summaryId(id)).entered)
      })
    }) ?? false), [active, scope, group, builder, managedNodeKinds, key])
    const subscribe = useCallback((listener: () => void) => {
      if (!active || admitted.current.entered) return () => {}
      const owners = group?.members.map(member => identity(member.key, member.groupPart)) ?? []
      let offSources: (() => void) | undefined
      const notify = () => { if (!admitted.current.entered) listener() }
      const bind = () => {
        offSources?.()
        offSources = scope.playback.subscribeSourceChanges(owners.flatMap(owner => scope.sourceIds(owner)), notify)
      }
      // Subscribe to membership as well as progress: an initially empty
      // Assistant may acquire its first block without changing the Chat group.
      const offOwners = scope.subscribeOwners(owners, () => { bind(); notify() })
      bind()
      const off = () => {
        offOwners()
        offSources?.()
        if (subscription.current === off) subscription.current = undefined
      }
      subscription.current = off
      return off
    }, [active, scope, group, key])
    const entered = useSyncExternalStore(subscribe, read, read)
    if (active) admitted.current.entered ||= entered
    useLayoutEffect(() => { if (active && entered) subscription.current?.() }, [active, entered])
    const visible = !active || admitted.current.entered ? group : undefined
    return selector ? selector(visible) : visible
  }, [props.useChatGroup, scope, active, builder, managedNodeKinds])
  const sources = active ? props.entries.flatMap<ReactNode>((entry, index) => {
    const getNode = (key: string) => builder?.get(key)
    if (entry.kind === 'node') {
      if (!hasLiveSource(scope, getNode(entry.key))) return []
      return [createElement(PlaybackNodeSource, { key: identity(entry.key, entry.groupPart), flow: props, scope,
        nodeKey: entry.key, groupPart: entry.groupPart, order: [index, 0], managedKinds: managedNodeKinds })]
    }
    const group = readGroup?.(String(props.sessionId), entry.key)
    // Official keyed sources let static groups bypass the observer tree too.
    // A reduced/custom Flow without those readers keeps the group observer.
    if (readGroup !== undefined && (group === undefined || group.data.closed)
      && !group?.members.some(member => hasLiveSource(scope, getNode(member.key)))) return []
    return [createElement(PlaybackGroupSource, { key: `group:${entry.key}`, flow: props, scope,
      groupKey: entry.key, order: [index], managedKinds: managedNodeKinds, builder })]
  }) : []
  const context = useMemo(() => ({ scope, active }), [scope, active])
  return createElement(PlaybackContext.Provider, { value: context }, ...sources,
    createElement('template', { key: 'layout-scope', ref: layoutAnchor, hidden: true }),
    createElement(Inner, { ...props, key: 'official-flow', useGroupAction, useChatGroup: useChatGroup as ChatFlowSlotProps['useChatGroup'] }))
}

/** Wrap the shipped renderer, changing only its displayed data. No second Chat UI. */
export function SessionPlaybackNode({ Inner, owner }: { Inner: ComponentType<any>; owner: NodeProps }): ReactNode {
  const context = useContext(PlaybackContext)
  const node = owner.node as NonNullable<SourceNode> | undefined
  const attached = useRef(false)
  if (context === null || node === undefined) return createElement(Inner, owner)
  if (node.kind === 'assistant-step') {
    const live = context.active && hasLiveSource(context.scope, node)
    // An open tail may later acquire live suffixes. Preserve its native state
    // across that transition; settled historical rows never mount this owner.
    attached.current ||= live || node.data.status === 'running'
    if (!attached.current) return createElement(StaticPlaybackAssistant, {
      Inner: Inner as ComponentType<AssistantProps>, owner: owner as unknown as AssistantProps, active: context.active,
    })
    const admission = live ? playbackAdmission(context.scope, node, owner.groupPart) : { ids: [], liveIds: [] }
    const ownerKey = identity(node.key, owner.groupPart)
    return createElement(SessionPlaybackAssistant, { Inner: Inner as ComponentType<AssistantProps>,
      owner: owner as unknown as AssistantProps, scope: context.scope, ownerKey, liveIds: admission.liveIds })
  }
  if (node.kind === 'turn-tail') {
    const admission = playbackAdmission(context.scope, node, owner.groupPart)
    // Once attached, keep the same native footer through settings changes.
    attached.current ||= context.active && admission.liveIds.length > 0
    return attached.current
      ? createElement(SessionPlaybackLiveNode, { Inner, owner, scope: context.scope, admission, retainNative: true })
      : createElement(Inner, owner)
  }
  if (!context.active) return createElement(Inner, owner)
  const admission = playbackAdmission(context.scope, node, owner.groupPart)
  if (admission.liveIds.length === 0) return createElement(Inner, owner)
  return createElement(SessionPlaybackLiveNode, { Inner, owner, scope: context.scope, admission })
}

function SessionPlaybackLiveNode({ Inner, owner, scope, admission, retainNative = false }: {
  Inner: ComponentType<any>; owner: NodeProps; scope: PlaybackScope; admission: PlaybackAdmission; retainNative?: boolean
}) {
  const node = owner.node as NonNullable<SourceNode> | undefined
  const nativeEntered = useRef(false)
  const sourceKey = String(node?.key)
  const ownerKey = identity(sourceKey, owner.groupPart)
  const ids = useMemo(() => {
    if (node?.kind !== 'assistant-step') return [segmentId(sourceKey, -1)]
    const all = blockIds(scope, node)
    return node.data.blocks.flatMap((block, index) => {
      if (owner.groupPart === 'reasoning' && block.kind !== 'reasoning') return []
      if (owner.groupPart === 'response' && block.kind === 'reasoning') return []
      return block.kind === 'tool-call' ? [] : block.kind === 'reasoning'
        ? [summaryId(all[index]!), all[index]!] : [all[index]!]
    })
  }, [node, owner.groupPart, sourceKey, scope])
  const previous = useRef<readonly PlaybackDisplay[]>([])
  const read = useCallback(() => {
    const next = ids.map(id => scope.playback.read(id))
    if (next.length !== previous.current.length || next.some((value, index) => value !== previous.current[index])) previous.current = next
    return previous.current
  }, [scope, ids])
  const subscribe = useCallback((listener: () => void) =>
    scope.playback.subscribeSourceChanges(ids, listener), [scope, ids])
  useSyncExternalStore(subscribe, read, read)
  if (node?.kind !== 'assistant-step') {
    const entered = !scope.active || scope.playback.read(segmentId(sourceKey, -1)).entered
    nativeEntered.current ||= entered
    return entered || (retainNative && nativeEntered.current)
      ? createElement(SessionPlaybackAtomic, { Inner, owner, scope, sourceKey }) : null
  }
  return createElement(SessionPlaybackAssistant, { Inner: Inner as ComponentType<AssistantProps>,
    owner: owner as unknown as AssistantProps, scope, ownerKey, liveIds: admission.liveIds })
}

/** Native cards retain their elements; visible text shares the session clock. */
function SessionPlaybackAtomic({ Inner, owner, scope, sourceKey }: {
  Inner: ComponentType<any>; owner: NodeProps; scope: PlaybackScope; sourceKey: string
}) {
  const root = useRef<HTMLDivElement>(null)
  const speed = useRef(scope.speedCps)
  speed.current = scope.speedCps
  const extent = useRef<number | null>(null)
  const id = segmentId(sourceKey, -1)
  const [entering, setEntering] = useState(() => scope.preferences.controlScroll && scope.animatedOwners.has(sourceKey) && scope.playback.read(id).pending)
  const revealInitial = useRef(scope.playback.read(id).pending)
  const [captured, setCaptured] = useState(false)
  const [textPending, setTextPending] = useState(false)
  const ready = useCallback(() => { setCaptured(true) }, [])
  const commit = useCallback(() => { notifyFollowCommit(root.current) }, [])
  const ownerKey = identity(sourceKey, owner.groupPart)
  const sourceOrder = scope.cardOrder(ownerKey)
  const orderKey = sourceOrder.join(',')
  const textOrder = useMemo(() => [...sourceOrder.slice(0, -1), 1], [orderKey])
  usePlaybackDomText(root, { playback: scope.playback, owner: `${ownerKey}:visible`, order: textOrder,
    animate: scope.isAnimated(id), enabled: scope.active, revealInitial: revealInitial.current,
    onReady: ready, onPendingChange: setTextPending, onCommit: commit })
  const finish = useCallback(() => {
    extent.current = null
    setEntering(false)
    scope.playback.acknowledgePresentation(id)
  }, [scope, id])
  const awaiting = scope.playback.read(id).pending
  useLayoutEffect(() => {
    if (!captured) return
    if (!awaiting) { extent.current = null; setEntering(false); return }
    const element = root.current
    const port = element?.closest<HTMLElement>('[data-conversation-scroll]')
    // No controlled scroll entrance exists without a measurable native port.
    // Release immediately instead of waiting for a callback that cannot arrive.
    if (!entering || !scope.preferences.controlScroll || !port?.isConnected || port.clientHeight <= 0
      || !element || element.getBoundingClientRect().height <= 0) finish()
  }, [scope, entering, awaiting, captured, scope.preferences.controlScroll, finish])
  const growth = useCallback((delta: number) => {
    if (!scope.preferences.controlScroll || !scope.playback.read(id).pending) return
    extent.current = (extent.current ?? 0) + delta
    setEntering(true)
    notifyFollowCommit(root.current)
  }, [scope, id])
  return createElement(FollowHost, {
    className: css.atomicHost,
    active: textPending, entrance: entering && scope.playback.read(id).pending,
    onEntranceSettled: finish, onGrowth: scope.preferences.controlScroll && awaiting ? growth : undefined,
    entranceExtentRef: extent, speedCpsRef: speed, hostRef: root, revealScaleRef: scope.revealScale,
    predictive: false, controlScroll: scope.preferences.controlScroll,
    children: createElement(Inner, owner),
  })
}

function ReasoningBodyRegistration({ scope, keys, children }: { scope: PlaybackScope; keys: string; children: ReactNode }) {
  const token = useId()
  useLayoutEffect(() => {
    const off = (JSON.parse(keys) as string[]).map(key => scope.setFlag(`expanded:${key}`, token, true))
    return () => { for (const release of off) release() }
  }, [scope, keys, token])
  return createElement(Fragment, null, children)
}

function SessionPlaybackAssistant({ Inner, owner, scope, ownerKey, liveIds }: {
  Inner: ComponentType<AssistantProps>; owner: AssistantProps; scope: PlaybackScope; ownerKey: string; liveIds: readonly string[]
}): ReactNode {
  const { node } = owner
  const root = useRef<HTMLElement>(null)
  const anchor = useRef<HTMLTemplateElement>(null)
  const resolveRoot = useCallback(() => {
    const marker = anchor.current
    return marker?.closest<HTMLElement>('[data-chat-node-key]')
      ?? (marker?.nextElementSibling as HTMLElement | null) ?? null
  }, [])
  const anchorRef = useCallback((marker: HTMLTemplateElement | null) => {
    anchor.current = marker
    root.current = resolveRoot()
  }, [resolveRoot])
  // Refresh the host after native refs attach and before DOM-text effects read it.
  useLayoutEffect(() => { root.current = resolveRoot() })
  const speed = useRef(scope.speedCps)
  speed.current = scope.speedCps
  const revealed = useRef(0)
  const ids = blockIds(scope, node)
  const identities = scope.blocks(node)
  const live = useMemo(() => new Set(liveIds), [liveIds])
  const playbackIds = useMemo(() => node.data.blocks.flatMap((block, index) => {
    const id = ids[index]!
    if (!live.has(id) || block.kind === 'tool-call') return []
    return block.kind === 'reasoning' ? [summaryId(id), id] : [id]
  }), [node.data.blocks, ids, live])
  const previous = useRef<readonly PlaybackDisplay[]>([])
  const read = useCallback(() => {
    const next = playbackIds.map(id => scope.playback.read(id))
    if (next.length !== previous.current.length || next.some((value, index) => value !== previous.current[index])) previous.current = next
    return previous.current
  }, [scope, playbackIds])
  const subscribe = useCallback((listener: () => void) =>
    scope.playback.subscribeSourceChanges(playbackIds, listener), [scope, playbackIds])
  useSyncExternalStore(subscribe, read, read)
  const diagnosticActive = useSyncExternalStore(subscribeDiagnostics, readDiagnosticActive, readDiagnosticActive)
  const isStatic = !scope.active || liveIds.length === 0
  const nativeEntered = useRef(false)
  const disclosureControls = isStatic ? EMPTY_SOURCE_IDS : node.data.blocks.flatMap((block, index) => {
    if (block.kind !== 'reasoning') return []
    const id = ids[index]!
    return [`disclosure-known:${id}`, `expanded:${id}`, `manual:${id}`]
  })
  usePlaybackControls(scope, disclosureControls)
  const disclosed = useRef(new Map<string, string>())
  const mountedReasoning = useRef<readonly string[]>([])
  const reasoningShape = JSON.stringify(node.data.blocks.flatMap((block, index) => block.kind === 'reasoning' ? [ids[index]!] : []))
  const officialDisclosure = owner.useDisclosure
  const reasoningPending = !isStatic && node.data.blocks.some((block, index) => {
    const id = ids[index]!
    if (block.kind !== 'reasoning' || !live.has(id) || !scope.reasoningAutoPlayback(id) || !scope.isAnimated(id)) return false
    const display = scope.playback.read(id)
    return hasVisibleReasoningBody(display) && display.pending
  })
  const useDisclosure = useMemo(() => function usePlaybackDisclosure() {
    const disclosure = officialDisclosure()
    const token = useId()
    const manual = useRef(false)
    const autoOpened = useRef(false)
    const [id, setId] = useState<string>()
    const display = id === undefined ? undefined : scope.playback.read(id)
    const autoExpand = !manual.current && id !== undefined && scope.reasoningAutoPlayback(id)
      && !isStatic && scope.isAnimated(id) && hasVisibleReasoningBody(display) && display?.pending === true
    useLayoutEffect(() => {
      // Each official ReasoningRow calls the same no-argument hook. Bind its
      // stable hook token to its mounted native block, not the whole owner.
      const previous = disclosed.current.get(token)
      if (previous !== undefined && mountedReasoning.current.includes(previous)) return
      const assigned = new Set(disclosed.current.values())
      const id = mountedReasoning.current.find(key => !assigned.has(key))
      if (id === undefined) disclosed.current.delete(token)
      else {
        disclosed.current.set(token, id)
        // A disclosure already open before this plugin acts is native/manual.
        if (manual.current || (disclosure.expanded && !autoOpened.current)) scope.takeOverReasoning(id)
      }
      setId(id)
    }, [scope, token, reasoningShape, isStatic])
    useLayoutEffect(() => () => { disclosed.current.delete(token) }, [scope, token])
    useLayoutEffect(() => {
      if (id === undefined) return
      const release = scope.setFlag(`disclosure-known:${id}`, token, true)
      const releaseExpanded = scope.setFlag(`expanded:${id}`, token, disclosure.expanded)
      return () => { release(); releaseExpanded() }
    }, [scope, token, id, disclosure.expanded])
    useLayoutEffect(() => {
      if (manual.current) return
      // Automatic expansion is one-way: completion or a setting change must
      // not force a disclosure opened by playback closed again.
      if (autoExpand && !disclosure.expanded) {
        autoOpened.current = true
        disclosure.setExpanded(true)
      }
    }, [disclosure.setExpanded, disclosure.expanded, autoExpand])
    const takeOver = () => {
      manual.current = true
      autoOpened.current = false
      const id = disclosed.current.get(token)
      if (id !== undefined) scope.takeOverReasoning(id)
    }
    return { ...disclosure,
      setExpanded: (value: boolean) => { takeOver(); disclosure.setExpanded(value) },
      toggle: () => { takeOver(); disclosure.toggle() },
    }
  }, [officialDisclosure, ownerKey, scope, reasoningPending, reasoningShape, isStatic])
  const projected: AssistantBlock[] = isStatic ? [...(scope.active ? staticDisplayBlocks(node) : node.data.blocks)] : []
  const blockProbe: AssistantBlockProbe[] = []
  let pending = false
  let entered = node.data.status === 'interrupted'
  const sealed = sealedBlocks(node)
  if (isStatic) for (const [index, block] of node.data.blocks.entries()) {
    if (block.kind === 'tool-call') continue
    if (owner.groupPart === 'reasoning' && block.kind !== 'reasoning') continue
    if (owner.groupPart === 'response' && block.kind === 'reasoning') continue
    const text = block.kind === 'text' || block.kind === 'reasoning' ? block.text : ''
    entered ||= block.kind !== 'text' && block.kind !== 'reasoning' || text.trim() !== ''
    blockProbe.push({ index, kind: block.kind, phase: 'static', placeholder: false,
      sourceUnits: text.length, projectedUnits: text.length })
  }
  if (!isStatic) for (const [index, block] of node.data.blocks.entries()) {
    const relevant = owner.groupPart === 'reasoning' ? block.kind === 'reasoning'
      : owner.groupPart === 'response' ? block.kind !== 'reasoning' : true
    if (!relevant || block.kind === 'tool-call') { projected.push(block); continue }
    const id = ids[index]!
    const isLive = live.has(id)
    const display = isLive ? scope.playback.read(id) : undefined
    if (block.kind !== 'text' && block.kind !== 'reasoning') {
      if (!isLive || display?.entered) {
        entered ||= !isLive || display?.entered === true
        projected.push(block)
      } else projected.push({ kind: 'text', text: '' })
      blockProbe.push({ index, kind: block.kind,
        phase: !isLive ? 'native' : display?.entered ? 'entered' : 'queued',
        placeholder: isLive && display?.entered !== true, sourceUnits: 0, projectedUnits: 0 })
      continue
    }
    const baseline = scope.baseline.readBlock({ turn: node.data.turn, step: node.data.step,
      attemptId: identities[index]!.attemptId, blockIndex: identities[index]!.wireIndex, blockSeq: identities[index]!.seq }, block.text)
    const visibleDisplay = display?.entered || !baseline.animate
      ? display ?? { text: block.text, entered: true, pending: false } as PlaybackDisplay
      : { text: baseline.initialText, entered: baseline.initialText !== '', pending: display?.pending ?? false } as PlaybackDisplay
    const reasoningRunning = block.kind === 'reasoning' && node.data.status === 'running'
      && index === node.data.blocks.length - 1 && sealed[index] !== true
    const autoBody = block.kind === 'reasoning' && scope.reasoningAutoPlayback(id)
    const summaryDisplay = block.kind === 'reasoning' && isLive ? scope.playback.read(summaryId(id)) : undefined
    const rawVisible = block.kind !== 'reasoning' || visibleReasoningText(block.text).trim() !== ''
    // A hidden summary can enter before the body receives any reveal budget.
    // Admit the native header, group and automatic disclosure with visible text.
    const bodyEntered = autoBody ? hasVisibleReasoningBody(visibleDisplay) : rawVisible && visibleDisplay.entered
    const summaryEntered = !isLive || bodyEntered || (!autoBody && rawVisible && summaryDisplay?.entered === true)
    // Completion restores the native preview only after the queue admits this
    // block. An earlier reopened source can revoke that permission again.
    const summary = block.kind === 'reasoning' ? isLive && reasoningRunning ? summaryDisplay
      : { text: summaryEntered ? reasoningSummary(block.text, reasoningRunning).text : '',
        entered: summaryEntered, pending: false } as PlaybackDisplay : undefined
    const admitted = !isLive || bodyEntered || (!autoBody && rawVisible && summary?.entered === true)
    pending ||= isLive && (block.kind !== 'reasoning' || autoBody) && scope.isAnimated(id) && visibleDisplay.pending
    pending ||= isLive && summary !== undefined && scope.isAnimated(summaryId(id)) && summary.pending
    entered ||= admitted
    const collapsed = block.kind === 'reasoning' && (!scope.hasDisclosureState(id) || scope.reasoningCollapsed(id))
    const summaryText = block.kind === 'reasoning'
      ? reasoningPreviewProjection(summary?.text ?? '', block.text) : ''
    // Plain whitespace already paints no Markdown; sealed ZWSP-only blocks
    // need an empty projection too, while keeping their source and queue state.
    const invisibleText = invisibleSealedText(block, sealed[index])
    const text = block.kind !== 'reasoning' ? invisibleText ? '' : visibleDisplay.text
      : collapsed ? summaryText
        : !autoBody ? block.text : visibleDisplay.text !== '' ? visibleDisplay.text
          : admitted ? `<signature>${id}</signature>\u200B` : ''
    projected.push(!admitted ? { kind: 'text', text: '' }
      : block.kind === 'text' || block.kind === 'reasoning' ? { ...block, text } : block)
    const sourceText = block.kind === 'text' || block.kind === 'reasoning' ? block.text : ''
    const phase = !isLive ? 'native' : !admitted ? 'queued'
      : text.length === 0 ? 'entered-empty'
        : visibleDisplay.pending ? 'revealing' : 'complete'
    blockProbe.push({ index, kind: block.kind, phase, placeholder: !admitted,
      sourceUnits: sourceText.length, projectedUnits: text.length })
  }
  const blockProbeRef = useRef<readonly AssistantBlockProbe[]>([])
  blockProbeRef.current = blockProbe
  const blockProbeKey = JSON.stringify(blockProbe.map(({ index, kind, phase, placeholder }) => [index, kind, phase, placeholder]))
  const placeholderCount = blockProbe.reduce((count, block) => count + Number(block.placeholder), 0)
  useLayoutEffect(() => {
    // Historical/static rows are deliberately omitted: the probe targets only
    // blocks that can be waiting in this session's playback queue.
    if (!diagnosticActive || isStatic) return
    const row = root.current ?? resolveRoot()
    if (row === null) return
    const recordLayout = (mode: string, measuredRowHeight?: number): void => {
      const currentPort = row.closest<HTMLElement>('[data-conversation-scroll]')
      const currentFlow = currentPort?.querySelector<HTMLElement>('[data-chat-transcript]')
        ?? currentPort?.querySelector<HTMLElement>('[data-chat-flow]') ?? null
      const rowRect = row.getBoundingClientRect()
      const flowRect = currentFlow?.getBoundingClientRect()
      const rowStyle = getComputedStyle(row)
      const parentStyle = row.parentElement === null ? undefined : getComputedStyle(row.parentElement)
      const rowHeightPx = measuredRowHeight ?? rowRect.height
      const flowHeightPx = flowRect?.height
      // A zero-height row may still leave sibling spacing through its margins
      // or the parent's flex/grid gap; record those separately from its box.
      const rowTopInFlowPx = flowRect === undefined ? undefined : rowRect.top - flowRect.top
      const rowMarginTopPx = Number.parseFloat(rowStyle.marginTop)
      const rowMarginBottomPx = Number.parseFloat(rowStyle.marginBottom)
      // Unsupported, normal and unresolved percentage/calc gaps are not pixels.
      const parentRowGap = parentStyle?.rowGap?.trim()
      const parentRowGapPx = parentRowGap?.endsWith('px') ? Number.parseFloat(parentRowGap) : Number.NaN
      const scrollHeightPx = currentPort?.scrollHeight
      const scrollTopPx = currentPort?.scrollTop
      const clientHeightPx = currentPort?.clientHeight
      debugRuntime.recordDiagnostic('assistant-layout', {
        event: `assistant-layout:${node.data.turn}:${node.data.step}:${mode}`,
        mode, turn: node.data.turn, step: node.data.step,
        pendingNodes: blockProbeRef.current.filter(block => block.placeholder).length,
        records: blockProbeRef.current.length,
        ...(rowHeightPx === undefined ? {} : { rowHeightPx }),
        ...(rowTopInFlowPx === undefined ? {} : { rowTopInFlowPx }),
        ...(Number.isFinite(rowMarginTopPx) ? { rowMarginTopPx } : {}),
        ...(Number.isFinite(rowMarginBottomPx) ? { rowMarginBottomPx } : {}),
        ...(Number.isFinite(parentRowGapPx) ? { parentRowGapPx } : {}),
        ...(flowHeightPx === undefined ? {} : { flowHeightPx }),
        ...(scrollHeightPx === undefined ? {} : { scrollHeightPx }),
        ...(scrollTopPx === undefined ? {} : { scrollTopPx }),
        ...(clientHeightPx === undefined ? {} : { clientHeightPx }),
        followReservePx: debugRuntime.getSnapshot().metrics.followReservePx,
      })
    }
    for (const block of blockProbeRef.current) debugRuntime.recordDiagnostic('assistant-block', {
      event: `assistant-block:${node.data.turn}:${node.data.step}:${block.index}:${block.phase}`,
      turn: node.data.turn, step: node.data.step, blockIndex: block.index, blockKind: block.kind,
      blockPhase: block.phase, sourceUnits: block.sourceUnits, projectedUnits: block.projectedUnits,
      placeholderCount,
    })
    recordLayout('projection')
    if (typeof ResizeObserver === 'undefined') return
    const observer = new ResizeObserver(entries => {
      const entry = entries.find(candidate => candidate.target === row)
      recordLayout('resize', entry?.contentRect.height)
    })
    observer.observe(row)
    return () => observer.disconnect()
  }, [diagnosticActive, isStatic, blockProbeKey, node.data.turn, node.data.step, resolveRoot, placeholderCount])
  // An empty running row is static before its first live block arrives. It
  // must not latch admission and leave a native shell ahead of the queue.
  nativeEntered.current ||= entered
  mountedReasoning.current = isStatic ? [] : projected.flatMap((block, index) => block.kind === 'reasoning' && block.text.trim() !== ''
    && (owner.groupPart === undefined || owner.groupPart === 'reasoning') ? [ids[index]!] : [])
  const displayedLength = isStatic ? 0 : projected.reduce((sum, block) => sum + (block.kind === 'text' || block.kind === 'reasoning' ? block.text.length : 0), 0)
  useLayoutEffect(() => {
    revealed.current = displayedLength
    if (pending) notifyFollowCommit(root.current)
  }, [displayedLength, pending])
  const renderSlot = useMemo(() => {
    if (isStatic || owner.renderSlot === undefined) return undefined
    const render = owner.renderSlot
    const raw = new Map<string, { original: string; indices: number[]; bodyText: string } | undefined>()
    for (const [index, block] of projected.entries()) {
      const original = node.data.blocks[index]
      if (block.kind !== 'reasoning' || original?.kind !== 'reasoning') continue
      const bodyText = live.has(ids[index]!) && scope.reasoningAutoPlayback(ids[index]!)
        ? scope.playback.read(ids[index]!).text : original.text
      const previous = raw.get(block.text)
      if (!raw.has(block.text)) {
        raw.set(block.text, { original: original.text, indices: [index], bodyText })
      } else if (previous === undefined || previous.original !== original.text || previous.bodyText !== bodyText) {
        raw.set(block.text, undefined)
      } else {
        raw.set(block.text, { ...previous, indices: [...previous.indices, index] })
      }
    }
    return ((name: string, props: Record<string, unknown>, ...args: unknown[]) => {
      if (name === 'conversation.chat.reasoning.body' && typeof props.rawText === 'string') {
        const source = raw.get(props.rawText)
        if (source !== undefined) {
          const children = (render as Function)(name, { ...props, rawText: source.original, text: visibleReasoningText(source.bodyText) }, ...args)
          // Equal text cannot identify a row. Its own disclosure hook registers
          // expansion precisely; never let one body's token expand another row.
          return source.indices.length === 1 ? createElement(ReasoningBodyRegistration, {
            scope, keys: JSON.stringify([ids[source.indices[0]!]!]), children,
          }) : children
        }
      }
      return (render as Function)(name, props, ...args)
    }) as AssistantProps['renderSlot']
  }, [isStatic, owner.renderSlot, node.data.blocks, projected, ownerKey, scope, live])
  // Official Flow spacing relies on an unadmitted renderer slot staying :empty.
  if (scope.active && !nativeEntered.current) return null
  const native = createElement(Inner, { ...owner, key: 'official', useDisclosure,
    ...(!isStatic && renderSlot !== undefined ? { renderSlot } : {}),
    ...(!isStatic || scope.active ? { node: { ...node, data: { ...node.data, blocks: projected,
      status: pending ? 'running' : node.data.status } } } : {}) })
  const follow = !isStatic && entered ? createElement(FollowHost, {
    key: 'follow', externalHost: true, resolveHost: resolveRoot, hostRef: root,
    active: pending, speedCpsRef: speed, revealedCharsRef: revealed,
    revealScaleRef: scope.revealScale, controlScroll: scope.preferences.controlScroll, predictive: false,
  }) : null
  return createElement(Fragment, null,
    createElement('template', { key: 'anchor', ref: anchorRef, 'data-session-playback-anchor': '',
      className: scope.active ? css.projectionAnchor : undefined }),
    native,
    follow,
  )
}
