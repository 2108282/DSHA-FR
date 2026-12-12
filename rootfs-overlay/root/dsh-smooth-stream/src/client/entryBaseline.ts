import type { SessionId } from '@deepseek-ai/dsh-client-connection/client'
import { isFinalNewlineTrim } from './playbackText.ts'

/** Only the borrowed, observable faces are needed; this helper never retains a Session. */
interface SnapshotSource<T> {
  getSnapshot(): T
  subscribe(listener: () => void): () => void
}
interface EntryEvent {
  readonly type: string
  readonly seq: number
  readonly surfaceOp?: unknown
  readonly data: unknown
}
interface Entry {
  readonly type: string
  readonly event: EntryEvent
}
export interface EntryBaselineWindow {
  readonly entries: readonly Entry[]
  readonly revision: number
  readonly change: {
    readonly kind: 'replace' | 'prepend' | 'append' | 'settle-assistant'
    readonly entries?: readonly Entry[]
    readonly attemptId?: string
    readonly entry?: Entry
  }
}
export interface EntryBaselineBinding {
  readonly session: SnapshotSource<{ readonly openState: 'cold' | 'loading' | 'open' | 'error' }>
  readonly eventSource: SnapshotSource<EntryBaselineWindow>
}
export interface EntryBaselineSource {
  binding(id: SessionId): EntryBaselineBinding | undefined
}

export interface EntryBlockSource {
  readonly turn: number
  readonly step: number
  readonly attemptId: string | undefined
  /** Raw/wire index, never the official compact node.data.blocks index. */
  readonly blockIndex: number | undefined
  readonly blockSeq: number | undefined
}
export interface EntryBlockBaseline {
  /** A UTF-16 prefix of the supplied text. Use Array.from(initialText).length for playback points. */
  readonly initialText: string
  readonly animate: boolean
  /** Changes on replacement/rebind, even when the attempt and wire index stay the same. */
  readonly generation: string
}
export interface EntryBaseline {
  readBlock(source: EntryBlockSource, text: string): EntryBlockBaseline
  /** Constant-time admission before asking the official node for its block mapping. */
  isLiveStep(turn: number, step: number): boolean
  /** Test stream provenance without copying a potentially large text prefix. */
  isAnimatedBlock(source: EntryBlockSource): boolean
  /** Freeze everything already observed without rereading the session event window. */
  setPlaybackActive(active: boolean): void
  /** Recover the exact wire identity after the official assembler retires an attempt. */
  settledBlock(turn: number, step: number, seq: number, index: number, kind: string): EntryBlockSource | undefined
  /** Exact event seq; callers using synthetic Chat seq offsets must remove those offsets. */
  isLiveSeq(seq: number): boolean
  readonly subscribe: (listener: () => void) => () => void
  readonly getSnapshot: () => number
  dispose(): void
}

interface BlockBaselineState {
  readonly seq: number
  readonly kind: string
  baseline: string
  /** Borrow live fragments without assembling them until playback is disabled. */
  pending: string[]
  live: boolean
}
interface ChunkData {
  readonly attemptId?: unknown
  readonly turn?: unknown
  readonly step?: unknown
  readonly chunk?: {
    readonly type?: unknown
    readonly index?: unknown
    readonly blockType?: unknown
    readonly text?: unknown
    readonly block?: { readonly type?: unknown; readonly text?: unknown }
  }
}

function stepKey(turn: number, step: number): string { return JSON.stringify([turn, step]) }

let sessions: EntryBaselineSource | undefined
let nextEpoch = 0
const observers = new Set<Baseline>()
interface FallbackBaselineRecord {
  readonly source: EntryBaselineSource
  readonly baseline: EntryBaseline
  readonly leases: Set<symbol>
}
const fallbackBaselines = new Map<string, FallbackBaselineRecord>()
const FALLBACK_BASELINE_LIMIT = 8

/**
 * A fallback Chat renderer has no Flow scope to own its entry baseline. Share
 * one baseline across its rows so a later mount can distinguish session history
 * from events appended after the first row entered the view.
 */
export interface FallbackEntryBaseline {
  readonly baseline: EntryBaseline
  retain(): () => void
}

/** Install once from the Client context, and return its context-owned disposer. */
export function installEntryBaselineSource(source: EntryBaselineSource): () => void {
  const previous = sessions
  sessions = source
  for (const observer of observers) observer.refresh()
  return () => {
    if (sessions !== source) return
    sessions = previous
    for (const observer of observers) observer.refresh()
  }
}

/** Create at session entry, before delayed Conversation/React publications, and dispose at departure. */
export function createEntryBaseline(sessionId: string): EntryBaseline {
  const baseline = new Baseline(sessionId)
  baseline.refresh()
  return baseline
}

/** Shared baseline for keyed renderers that run without SessionPlaybackFlow. */
export function getFallbackEntryBaseline(sessionId: string): FallbackEntryBaseline | undefined {
  const source = sessions
  if (source === undefined) return undefined
  let record = fallbackBaselines.get(sessionId)
  if (record !== undefined && record.source !== source) {
    record.baseline.dispose()
    fallbackBaselines.delete(sessionId)
    record = undefined
  }
  if (record === undefined) {
    const baseline = createEntryBaseline(sessionId)
    record = { source, baseline, leases: new Set() }
  } else {
    fallbackBaselines.delete(sessionId)
  }
  fallbackBaselines.set(sessionId, record)

  while (fallbackBaselines.size > FALLBACK_BASELINE_LIMIT) {
    const candidate = [...fallbackBaselines.entries()].find(([key, value]) =>
      key !== sessionId && value.leases.size === 0)
    if (candidate === undefined) break
    fallbackBaselines.delete(candidate[0])
    candidate[1].baseline.dispose()
  }

  return {
    baseline: record.baseline,
    retain: () => {
      if (record!.leases.size === 0) {
        // Keep source revisions contiguous only while committed fallback rows exist.
        record!.baseline.subscribe(() => {})
      }
      const token = Symbol(sessionId)
      record!.leases.add(token)
      return () => queueMicrotask(() => {
        if (!record!.leases.delete(token) || record!.leases.size !== 0) return
        if (fallbackBaselines.get(sessionId) !== record) return
        fallbackBaselines.delete(sessionId)
        record!.baseline.dispose()
      })
    },
  }
}

function blockKey(turn: number, step: number, attemptId: string, index: number): string {
  return JSON.stringify([turn, step, attemptId, index])
}

function safePrefix(text: string, baseline: string): string {
  let end = Math.min(baseline.length, text.length)
  const before = text.charCodeAt(end - 1)
  const after = text.charCodeAt(end)
  if (before >= 0xD800 && before <= 0xDBFF && after >= 0xDC00 && after <= 0xDFFF) end--
  const prefix = text.slice(0, end)
  return baseline.startsWith(prefix) ? prefix : ''
}

/** Frozen-prefix/provenance metadata only. Official Conversation remains the content assembler. */
class Baseline implements EntryBaseline {
  private binding: EntryBaselineBinding | undefined
  private epoch = ++nextEpoch
  private revision = 0
  private sourceRevision: number | undefined
  private ready = false
  private playbackActive = true
  private disposed = false
  private readonly blocks = new Map<string, BlockBaselineState>()
  private readonly liveSeqs = new Set<number>()
  private readonly liveMessages = new Set<number>()
  private readonly liveSteps = new Set<string>()
  private readonly activeStepAttempts = new Map<string, string>()
  private readonly historyStepBarriers = new Set<string>()
  private readonly retiredAttempts = new Set<string>()
  private readonly settlements = new Map<string, readonly EntryBlockSource[]>()
  // Keep the immutable entry cut, not a Session or an eagerly materialized rope.
  // Only a later continuation of an unknown block needs its old wire prefix.
  private historyWindow: EntryBaselineWindow | undefined
  private historyEntries: readonly Entry[] | undefined
  private readonly hydratedAttempts = new Set<string>()
  private readonly listeners = new Set<() => void>()
  private unsubscribe: (() => void)[] = []

  constructor(private readonly sessionId: string) {}

  readonly subscribe = (listener: () => void): (() => void) => {
    if (this.disposed) return () => {}
    this.listeners.add(listener)
    observers.add(this)
    this.refresh()
    return () => {
      this.listeners.delete(listener)
      if (this.listeners.size !== 0) return
      for (const unsubscribe of this.unsubscribe.splice(0)) unsubscribe()
      observers.delete(this)
    }
  }
  readonly getSnapshot = (): number => this.revision

  refresh(): void {
    if (this.disposed) return
    const binding = sessions?.binding(this.sessionId as SessionId)
    if (binding !== this.binding) {
      for (const unsubscribe of this.unsubscribe.splice(0)) unsubscribe()
      this.binding = binding
      this.reset()
      this.capture()
      this.publish()
    } else this.capture()
    if (binding !== undefined && this.listeners.size !== 0 && this.unsubscribe.length === 0) {
      // Attaching is a subscription effect, never a render-time side effect.
      // An abandoned StrictMode render therefore owns no source listeners.
      this.unsubscribe.push(binding.eventSource.subscribe(() => this.capture()))
      this.unsubscribe.push(binding.session.subscribe(() => this.capture()))
      this.capture()
    }
  }

  private reset(): void {
    this.epoch = ++nextEpoch
    this.sourceRevision = undefined
    this.ready = false
    this.blocks.clear()
    this.liveSeqs.clear()
    this.liveMessages.clear()
    this.liveSteps.clear()
    this.activeStepAttempts.clear()
    this.historyStepBarriers.clear()
    this.retiredAttempts.clear()
    this.settlements.clear()
    this.historyWindow = undefined
    this.historyEntries = undefined
    this.hydratedAttempts.clear()
  }

  private capture(): void {
    const binding = this.binding
    if (binding === undefined || this.disposed) return
    const window = binding.eventSource.getSnapshot()
    const open = binding.session.getSnapshot().openState === 'open'
    if (this.sourceRevision === window.revision) {
      if (!this.ready && open) { this.ready = true; this.publish() }
      return
    }
    const initial = this.sourceRevision === undefined
    const contiguous = initial || window.revision === this.sourceRevision! + 1
    this.sourceRevision = window.revision
    let presentationChanged = true
    if (initial || !contiguous || window.change.kind === 'replace') {
      // A discontinuity cannot prove which tail entries were live. Rebaseline
      // conservatively, and invalidate any queue owned by the old source epoch.
      this.epoch = ++nextEpoch
      this.blocks.clear()
      this.liveSeqs.clear()
      this.liveMessages.clear()
      this.liveSteps.clear()
      this.activeStepAttempts.clear()
      this.historyStepBarriers.clear()
      this.retiredAttempts.clear()
      this.settlements.clear()
      // Official entries is a lazy full-rope getter. Merely entering a retained
      // Session must not materialize or walk it. A replace already owns a plain
      // array in change.entries, which can be borrowed without reading content.
      this.historyWindow = window
      this.historyEntries = window.change.kind === 'replace' ? window.change.entries : undefined
      this.hydratedAttempts.clear()
      this.ready = open || (!initial && window.change.kind === 'replace')
    } else if (window.change.kind === 'prepend') {
      // Old pages are static by default. No per-event or per-block registry is
      // needed, and pagination must not reset the live tail or its queued prefix.
    } else if (window.change.kind === 'append') {
      presentationChanged = this.consume(window.change.entries ?? [], this.ready && this.playbackActive)
    } else if (window.change.kind === 'settle-assistant') {
      this.settle(window.change.attemptId, window.change.entry)
      if (window.change.attemptId !== undefined) this.retiredAttempts.add(window.change.attemptId)
    }
    // settle-assistant retires transient entries; their provenance must survive
    // the official durable handoff until this entry lifetime ends or is replaced.
    if (open && !this.ready) { this.ready = true; presentationChanged = true }
    if (presentationChanged) this.publish()
  }

  /** A durable handoff can be the first packet after entry, without another chunk. */
  private hydrateStepAttempt(turn: number, step: number): string | undefined {
    if (this.historyStepBarriers.has(stepKey(turn, step))) return undefined
    const entries = this.historyEntries ?? this.historyWindow?.entries
    if (entries === undefined) return undefined
    for (let index = entries.length - 1; index >= 0; index--) {
      const entry = entries[index]!
      const event = entry.event
      const data = event.data as ChunkData | null
      if (entry.type === 'transient' && event.type === 'assistant/live-chunk') {
        // There is only one active wire attempt. Never borrow a retired or
        // unrelated attempt just because its final text has the same shape.
        if (data?.turn !== turn || data.step !== step || typeof data.attemptId !== 'string'
          || this.retiredAttempts.has(data.attemptId)) return undefined
        this.hydrateAttempt(turn, step, data.attemptId)
        return this.activeStepAttempts.get(stepKey(turn, step))
      }
      if (data?.turn === turn && data.step === step
        && (event.type === 'step/start' || event.type === 'step/end' || event.type === 'llm/retry'
          || event.type === 'assistant/message' || event.type === 'assistant/attempt')) return undefined
    }
    return undefined
  }

  /** Recover only the active attempt when its first observed packet is a continuation. */
  private hydrateAttempt(turn: number, step: number, attemptId: string): void {
    const identity = JSON.stringify([turn, step, attemptId])
    if (this.retiredAttempts.has(attemptId) || this.hydratedAttempts.has(identity)) return
    this.hydratedAttempts.add(identity)
    const entries = this.historyEntries ?? this.historyWindow?.entries
    if (entries === undefined) return
    const prefix: Entry[] = []
    for (let index = entries.length - 1; index >= 0; index--) {
      const entry = entries[index]!
      const event = entry.event
      const data = event.data as ChunkData | null
      if (entry.type === 'transient' && event.type === 'assistant/live-chunk') {
        // Official ClientAssistantStream has one active attempt. Earlier
        // attempts cannot contribute a prefix to this exact wire identity.
        if (data?.attemptId !== attemptId || data.turn !== turn || data.step !== step) break
        if (typeof data.chunk?.index === 'number'
          && !this.blocks.has(blockKey(turn, step, attemptId, data.chunk.index))) prefix.push(entry)
      } else if (data?.turn === turn && data.step === step
        && (event.type === 'step/start' || event.type === 'step/end' || event.type === 'llm/retry'
          || event.type === 'assistant/message' || event.type === 'assistant/attempt')) break
    }
    this.consume(prefix.reverse(), false, true)
  }

  private consume(entries: readonly Entry[], live: boolean, hydrating = false): boolean {
    let presentationChanged = false
    for (const entry of entries) {
      const event = entry.event
      // The event-window delta is the transport proof. Event timestamps and
      // renderer mount times say nothing about whether a packet is historical.
      // Replayed durable surface replacements also remain static on live follow.
      if (entry.type !== 'event' && entry.type !== 'transient') continue
      if (event.type === 'assistant/live-chunk' && entry.type !== 'transient') continue
      if (event.type === 'assistant/message' && event.surfaceOp !== 'append') continue
      const location = event.data as { turn?: unknown; step?: unknown } | null
      const step = typeof location?.turn === 'number' && typeof location.step === 'number'
        ? stepKey(location.turn, location.step) : undefined
      if (!hydrating && step !== undefined && (event.type === 'step/start' || event.type === 'step/end'
        || event.type === 'assistant/attempt' || event.type === 'llm/retry')) {
        this.activeStepAttempts.delete(step)
        this.historyStepBarriers.add(step)
      }
      // Once a block is already live, further text only extends its pending tail.
      // Its frozen entry prefix and generation stay equal; useChatNode publishes
      // the changed content without waking every historical Flow source.
      const data = event.type === 'assistant/live-chunk' ? event.data as ChunkData | null : undefined
      const chunk = data?.chunk
      if (!hydrating && typeof data?.turn === 'number' && typeof data.step === 'number'
        && typeof data.attemptId === 'string' && typeof chunk?.index === 'number'
        && chunk.type !== 'block-start'
        && !this.blocks.has(blockKey(data.turn, data.step, data.attemptId, chunk.index))) {
        this.hydrateAttempt(data.turn, data.step, data.attemptId)
      }
      const previous = typeof data?.turn === 'number' && typeof data.step === 'number'
        && typeof data.attemptId === 'string' && typeof chunk?.index === 'number'
        ? this.blocks.get(blockKey(data.turn, data.step, data.attemptId, chunk.index)) : undefined
      const deltaKind = chunk?.type === 'text-delta' ? 'text'
        : chunk?.type === 'reasoning-delta' ? 'reasoning' : undefined
      if (!live || previous?.live !== true || previous.kind !== deltaKind || typeof chunk?.text !== 'string') {
        presentationChanged = true
      }
      if (live) {
        this.liveSeqs.add(Number(event.seq))
        if (event.type === 'assistant/message' && event.surfaceOp === 'append') this.liveMessages.add(Number(event.seq))
        if (event.type === 'assistant/message' && typeof location?.turn === 'number' && typeof location.step === 'number') {
          this.liveSteps.add(stepKey(location.turn, location.step))
        }
      }
      if (!hydrating && event.type === 'assistant/message') {
        const attempt = typeof location?.turn === 'number' && typeof location.step === 'number'
          ? this.activeStepAttempts.get(stepKey(location.turn, location.step))
            ?? this.hydrateStepAttempt(location.turn, location.step) : undefined
        // Successful official handoff appends the durable message first, then
        // retires the attempt on step/end without repeating the entry payload.
        this.settle(attempt, entry)
        if (step !== undefined) this.historyStepBarriers.add(step)
      }
      if (event.type !== 'assistant/live-chunk') continue
      if (data === null || data === undefined || typeof data !== 'object' || typeof data.attemptId !== 'string'
        || typeof data.turn !== 'number' || typeof data.step !== 'number') continue
      if (chunk === undefined || typeof chunk.index !== 'number') continue
      const key = blockKey(data.turn, data.step, data.attemptId, chunk.index)
      const type = chunk.type
      if (type !== 'block-start' && type !== 'text-delta' && type !== 'reasoning-delta' && type !== 'block-end') continue
      const kind = type === 'block-start' ? chunk.blockType : type === 'block-end' ? chunk.block?.type
        : type === 'text-delta' ? 'text' : 'reasoning'
      if (typeof kind !== 'string') continue
      const reset = type === 'block-start' || previous === undefined || previous.kind !== kind
      const block: BlockBaselineState = reset
        ? { seq: Number(event.seq), kind, baseline: '', pending: [], live }
        : previous
      if (type === 'text-delta' || type === 'reasoning-delta') {
        if (typeof chunk.text !== 'string') continue
        block.pending.push(chunk.text)
        if (!live) {
          block.baseline += block.pending.join('')
          block.pending = []
        }
      } else if (type === 'block-end' && typeof chunk.block?.text === 'string') {
        const text = chunk.block.text
        // Final snapshots can fill or replace unshown live text. Only a proven
        // frozen prefix is already displayed; a longer snapshot cannot extend it.
        if (!live) block.baseline = text
        else if (!text.startsWith(block.baseline)) {
          block.baseline = isFinalNewlineTrim(block.baseline, text) ? text : ''
        }
        block.pending = text.length > block.baseline.length ? [text.slice(block.baseline.length)] : []
      }
      block.live ||= live
      this.blocks.set(key, block)
      this.activeStepAttempts.set(stepKey(data.turn, data.step), data.attemptId)
      if (live) this.liveSteps.add(stepKey(data.turn, data.step))
    }
    return presentationChanged
  }

  private settle(attemptId: string | undefined, entry: Entry | undefined): void {
    if (attemptId === undefined) return
    if (entry?.event.type !== 'assistant/message') {
      const location = entry?.event.data as { turn?: unknown; step?: unknown } | null | undefined
      if (typeof location?.turn === 'number' && typeof location.step === 'number') {
        this.historyStepBarriers.add(stepKey(location.turn, location.step))
      }
      for (const [step, attempt] of this.activeStepAttempts) {
        if (attempt === attemptId) {
          this.activeStepAttempts.delete(step)
          this.historyStepBarriers.add(step)
        }
      }
      return
    }
    const data = entry.event.data as { turn?: unknown; step?: unknown; message?: { content?: readonly { type: string }[] } } | null
    if (data === null || typeof data !== 'object' || typeof data.turn !== 'number' || typeof data.step !== 'number'
      || !Array.isArray(data.message?.content)) return
    const { turn, step } = data
    if (!this.activeStepAttempts.has(stepKey(turn, step)) && !this.historyStepBarriers.has(stepKey(turn, step))) {
      this.hydrateAttempt(turn, step, attemptId)
    }
    if (this.activeStepAttempts.get(stepKey(turn, step)) !== attemptId) return
    const collect = () => [...this.blocks].flatMap(([key, block]) => {
      const [blockTurn, blockStep, attempt, index] = JSON.parse(key) as [number, number, string, number]
      return blockTurn === turn && blockStep === step && attempt === attemptId ? [{ index, block }] : []
    }).sort((left, right) => left.index - right.index)
    let blocks = collect()
    // A block first seen at block-start needs no historical prefix. Settlement
    // may still need preceding blocks of the same attempt that never mounted.
    if (blocks.length !== data.message.content.length) {
      this.hydrateAttempt(turn, step, attemptId)
      blocks = collect()
    }
    this.activeStepAttempts.delete(stepKey(turn, step))
    this.historyStepBarriers.add(stepKey(turn, step))
    // An interrupted settlement can drop or replace blocks. Retain identities only
    // when the complete dense shape proves the wire mapping, never by text alone.
    if (blocks.length !== data.message.content.length || data.message.content.some((block, index) => block.type !== blocks[index]!.block.kind)) return
    this.settlements.set(JSON.stringify([turn, step, entry.event.seq]), blocks.map(({ index, block }) => ({
      turn, step, attemptId, blockIndex: index, blockSeq: block.seq,
    })))
  }

  settledBlock(turn: number, step: number, seq: number, index: number, kind: string): EntryBlockSource | undefined {
    this.refresh()
    const source = this.settlements.get(JSON.stringify([turn, step, seq]))?.[index]
    if (source?.attemptId === undefined || source.blockIndex === undefined) return undefined
    const block = this.blocks.get(blockKey(turn, step, source.attemptId, source.blockIndex))
    return block?.kind === kind && block.seq === source.blockSeq ? source : undefined
  }

  readBlock(source: EntryBlockSource, text: string): EntryBlockBaseline {
    this.refresh()
    const key = source.attemptId === undefined || source.blockIndex === undefined ? undefined
      : blockKey(source.turn, source.step, source.attemptId, source.blockIndex)
    const block = key === undefined ? undefined : this.blocks.get(key)
    const known = block !== undefined && source.blockSeq === block.seq
    const durable = source.blockSeq !== undefined && this.liveMessages.has(source.blockSeq)
    const animate = (known && block.live) || durable
    return {
      initialText: known && animate ? safePrefix(text, block.baseline) : durable ? '' : text,
      animate,
      generation: JSON.stringify([this.epoch, key, source.blockSeq]),
    }
  }

  isAnimatedBlock(source: EntryBlockSource): boolean {
    this.refresh()
    const key = source.attemptId === undefined || source.blockIndex === undefined ? undefined
      : blockKey(source.turn, source.step, source.attemptId, source.blockIndex)
    const block = key === undefined ? undefined : this.blocks.get(key)
    const known = block !== undefined && source.blockSeq === block.seq
    const durable = source.blockSeq !== undefined && this.liveMessages.has(source.blockSeq)
    return (known && block.live) || durable
  }

  isLiveStep(turn: number, step: number): boolean {
    this.refresh()
    return this.liveSteps.has(stepKey(turn, step))
  }

  setPlaybackActive(active: boolean): void {
    if (this.disposed || this.playbackActive === active) return
    this.playbackActive = active
    if (!active) {
      // The session baseline belongs to the session, not to the animation
      // toggle. Adopt the pending fragments in place so re-enabling never
      // replays output captured while disabled and never rescans event history.
      for (const block of this.blocks.values()) {
        block.live = false
        block.baseline += block.pending.join('')
        block.pending = []
      }
      this.liveSeqs.clear()
      this.liveMessages.clear()
      this.liveSteps.clear()
      // Frozen retired blocks keep their wire identity across a later enable.
    }
    this.epoch = ++nextEpoch
    this.publish()
  }

  isLiveSeq(seq: number): boolean {
    this.refresh()
    return this.liveSeqs.has(seq)
  }

  private publish(): void {
    this.revision++
    for (const listener of [...this.listeners]) listener()
  }

  dispose(): void {
    if (this.disposed) return
    this.disposed = true
    for (const unsubscribe of this.unsubscribe.splice(0)) unsubscribe()
    this.listeners.clear()
    this.blocks.clear()
    this.liveSeqs.clear()
    this.liveMessages.clear()
    this.liveSteps.clear()
    this.activeStepAttempts.clear()
    this.historyStepBarriers.clear()
    this.retiredAttempts.clear()
    this.settlements.clear()
    this.historyWindow = undefined
    this.historyEntries = undefined
    this.hydratedAttempts.clear()
    observers.delete(this)
  }
}
