import { DEFAULT_STREAM_PRODUCTION_TUNING, DEFAULT_STREAM_DEBUG_TUNING, type StreamDebugTuning } from '../settings.ts'
import { isFinalNewlineTrim } from './playbackText.ts'

export interface PlaybackSegment {
  id: string
  order: readonly number[]
  text: string
  sealed: boolean
  hidden?: boolean
  /** Hold the queue after entry until the visible atomic presentation acknowledges completion. */
  awaitPresentation?: boolean
  /** Explicit source identity; a changed generation never inherits reveal progress. */
  generation?: string | number
  /** Already visible entry prefix, in Unicode code points; zero also marks empty history. */
  baselineChars?: number
}

export interface PlaybackDisplay {
  text: string
  entered: boolean
  pending: boolean
}

export interface PlaybackConfiguration {
  charsPerSecond?: number
  maxLagChars?: number
  tuning?: Partial<StreamDebugTuning>
}

/** Receives only source IDs whose displayed state was dirtied by a publish. */
export type PlaybackChangeListener = (ids: readonly string[]) => void

interface SourceSubscription {
  readonly listener: PlaybackChangeListener
  readonly ids: Set<string>
  active: boolean
}

/** Callable cleanup with incremental membership updates for append-only DOM sources. */
export interface SourceChangeUnsubscribe {
  (): void
  add(id: string): void
  remove(id: string): void
}

export interface SessionPlaybackOptions extends PlaybackConfiguration {
  requestFrame?: (callback: (time: number) => void) => number
  cancelFrame?: (handle: number) => void
  now?: () => number
}

interface SegmentState {
  generation: string | number | undefined
  animate: boolean
  text: string
  points: string[]
  displayText: string
  consumed: number
  sealed: boolean
  hidden: boolean
  entered: boolean
  entryBaseline: boolean
  awaitPresentation: boolean
  baselineChars: number | undefined
  presentationPending: boolean
  fraction: number
  touched: number
}

const EMPTY_DISPLAY: PlaybackDisplay = Object.freeze({ text: '', entered: false, pending: false })
const LEDGER_LIMIT = 2048
const DEFAULT_CHARS_PER_SECOND = 60
const DEFAULT_MAX_LAG_CHARS = 256

function compareOrder(left: readonly number[], right: readonly number[]): number {
  const shared = Math.min(left.length, right.length)
  for (let index = 0; index < shared; index++) {
    const a = left[index]!
    const b = right[index]!
    if (a < b) return -1
    if (a > b) return 1
  }
  return left.length - right.length
}

function sameOrder(left: readonly number[], right: readonly number[]): boolean {
  return compareOrder(left, right) === 0
}

function isHighSurrogate(code: number): boolean {
  return code >= 0xD800 && code <= 0xDBFF
}

function isLowSurrogate(code: number): boolean {
  return code >= 0xDC00 && code <= 0xDFFF
}

/** Append only newly received code points; keep full scans for rewrites. */
function appendPoints(points: string[], previousText: string, nextText: string): boolean {
  if (!nextText.startsWith(previousText)) return false
  const previousLast = previousText.charCodeAt(previousText.length - 1)
  // A stream chunk can split a surrogate pair across publications. Rebuild that
  // boundary in place; completing the pair is still an append, not a rewrite.
  let suffixStart = previousText.length
  if (isHighSurrogate(previousLast)) {
    points.pop()
    suffixStart--
  }
  for (const point of nextText.slice(suffixStart)) points.push(point)
  return true
}

/** A single-clock playback queue shared by every owner in one session. */
export class SessionPlayback {
  private readonly requestFrame: (callback: (time: number) => void) => number
  private readonly cancelFrame: (handle: number) => void
  private readonly now: () => number
  private charsPerSecond = DEFAULT_CHARS_PER_SECOND
  private revealScale = 1
  private maxLagChars = DEFAULT_MAX_LAG_CHARS
  private tuning: StreamDebugTuning = { ...DEFAULT_STREAM_PRODUCTION_TUNING }
  private readonly owners = new Map<string, Map<string, PlaybackSegment>>()
  /** Reverse membership uses owner registration order, not source insertion order. */
  private readonly sourceOwners = new Map<string, Set<string>>()
  private readonly ownerOrdinals = new Map<string, number>()
  private nextOwnerOrdinal = 0
  private readonly states = new Map<string, SegmentState>()
  private readonly active = new Map<string, PlaybackSegment>()
  private readonly activeOwners = new Map<string, string>()
  private ordered: PlaybackSegment[] = []
  private readonly orderedIndices = new Map<string, number>()
  /** First index not yet known complete; mutations rewind it when they reopen earlier work. */
  private headIndex = 0
  private readonly dirtyDisplays = new Set<string>()
  private readonly displays = new Map<string, PlaybackDisplay>()
  /** Only state creation or active membership changes can alter eviction candidates. */
  private ledgerNeedsTrim = false
  private readonly listeners = new Set<() => void>()
  private readonly changeListeners = new Set<PlaybackChangeListener>()
  private readonly sourceListeners = new Map<string, Set<SourceSubscription>>()
  private enabled = true
  private disposed = false
  private frame: number | undefined
  /** Invalidates callbacks that the host delivers after cancellation. */
  private frameToken = 0
  private lastFrameTime: number | undefined
  private wholeChars = 0
  private revision = 0
  private pumpQueued = false
  private publishQueued = false
  private touchSequence = 0

  constructor(options: SessionPlaybackOptions = {}) {
    this.requestFrame = options.requestFrame
      ?? (callback => globalThis.requestAnimationFrame(callback))
    this.cancelFrame = options.cancelFrame
      ?? (handle => globalThis.cancelAnimationFrame(handle))
    this.now = options.now ?? (() => globalThis.performance.now())
    this.applyConfiguration(options)
  }

  /** Arrow fields keep these methods safe to pass directly to useSyncExternalStore. */
  readonly subscribe = (listener: () => void): (() => void) => {
    if (this.disposed) return () => {}
    this.listeners.add(listener)
    return () => { this.listeners.delete(listener) }
  }

  readonly subscribeChanges = (listener: PlaybackChangeListener): (() => void) => {
    if (this.disposed) return () => {}
    this.changeListeners.add(listener)
    return () => { this.changeListeners.delete(listener) }
  }

  /** Route dirty IDs directly to their owners, including equal-prefix host edits. */
  readonly subscribeSourceChanges = (ids: Iterable<string>, listener: PlaybackChangeListener): SourceChangeUnsubscribe => {
    const subscription: SourceSubscription = { listener, ids: new Set(), active: true }
    const remove = (id: string): void => {
      if (!subscription.active || !subscription.ids.delete(id)) return
      const listeners = this.sourceListeners.get(id)
      listeners?.delete(subscription)
      if (listeners?.size === 0) this.sourceListeners.delete(id)
    }
    const add = (id: string): void => {
      if (this.disposed || !subscription.active || subscription.ids.has(id)) return
      subscription.ids.add(id)
      let listeners = this.sourceListeners.get(id)
      if (listeners === undefined) this.sourceListeners.set(id, listeners = new Set())
      listeners.add(subscription)
    }
    const unsubscribe = (() => {
      if (!subscription.active) return
      for (const id of [...subscription.ids]) remove(id)
      subscription.active = false
    }) as SourceChangeUnsubscribe
    unsubscribe.add = add
    unsubscribe.remove = remove
    for (const id of ids) add(id)
    return unsubscribe
  }

  readonly getRevision = (): number => this.revision

  readonly read = (id: string): PlaybackDisplay => this.displays.get(id) ?? EMPTY_DISPLAY

  /** Read the synchronous engine state for DOM restoration before its queued publish. */
  readonly readCurrent = (id: string): PlaybackDisplay => {
    const segment = this.active.get(id)
    const state = this.states.get(id)
    return segment === undefined || state === undefined
      ? EMPTY_DISPLAY
      : {
          text: state.entered ? state.displayText : '',
          entered: state.entered,
          pending: !this.isComplete(state),
        }
  }

  upsert(owner: string, segments: readonly PlaybackSegment[], animate: boolean): void {
    if (this.disposed) return
    const previous = this.owners.get(owner)
    const next = new Map<string, PlaybackSegment>()
    const reopened = new Set<string>()
    for (const source of segments) {
      const previousState = this.states.get(source.id)
      const wasActive = this.active.has(source.id)
      const wasComplete = previousState !== undefined && this.isComplete(previousState)
      const segment: PlaybackSegment = {
        id: source.id,
        order: [...source.order],
        text: source.text,
        sealed: source.sealed,
        hidden: source.hidden === true,
        awaitPresentation: source.awaitPresentation === true,
        ...(source.generation === undefined ? {} : { generation: source.generation }),
        ...(source.baselineChars === undefined ? {} : { baselineChars: source.baselineChars }),
      }
      next.set(segment.id, segment)
      const changed = this.updateState(segment, animate)
      const updated = this.states.get(segment.id)!
      if ((!wasActive || wasComplete) && !this.isComplete(updated)) reopened.add(segment.id)
      // Source state is shared by ID across owners, so even a non-active owner
      // can reopen an earlier queue entry and must rewind the shared cursor.
      if (changed) this.rewindHead(segment.id)
    }
    const structureChanged = previous === undefined || previous.size !== next.size
      || [...next].some(([id, segment]) => {
        const old = previous.get(id)
        return old === undefined || !sameOrder(old.order, segment.order)
      })
    if (previous === undefined) this.ownerOrdinals.set(owner, ++this.nextOwnerOrdinal)
    for (const id of previous?.keys() ?? []) if (!next.has(id)) this.removeSourceOwner(id, owner)
    for (const id of next.keys()) this.addSourceOwner(id, owner)
    this.owners.set(owner, next)
    if (structureChanged) {
      this.reconcileActive(new Set([...(previous?.keys() ?? []), ...next.keys()]))
    } else {
      for (const segment of next.values()) {
        if (this.activeOwners.get(segment.id) !== owner) continue
        this.active.set(segment.id, segment)
        const index = this.orderedIndices.get(segment.id)
        if (index !== undefined) this.ordered[index] = segment
      }
    }
    if (!this.enabled) this.adoptAll(next.keys())
    else { this.rehideSuccessors(reopened); this.queuePump() }
    this.trimLedger()
  }

  /**
   * Update existing sources without rebuilding an owner's complete snapshot.
   * Use this for text-only edits whose queue order and membership are unchanged.
   */
  updateSegments(owner: string, segments: readonly PlaybackSegment[], animate: boolean): void {
    if (this.disposed) return
    const owned = this.owners.get(owner)
    if (owned === undefined) return
    const reopened = new Set<string>()
    let orderChanged = false
    for (const source of segments) {
      const previousSegment = owned.get(source.id)
      if (previousSegment === undefined) continue
      const segment: PlaybackSegment = {
        id: source.id,
        order: [...source.order],
        text: source.text,
        sealed: source.sealed,
        hidden: source.hidden === true,
        awaitPresentation: source.awaitPresentation === true,
        ...(source.generation === undefined ? {} : { generation: source.generation }),
        ...(source.baselineChars === undefined ? {} : { baselineChars: source.baselineChars }),
      }
      orderChanged ||= !sameOrder(previousSegment.order, segment.order)
      owned.set(segment.id, segment)
      if (this.activeOwners.get(segment.id) !== owner) continue
      const previous = this.states.get(segment.id)
      const wasComplete = previous !== undefined && this.isComplete(previous)
      this.active.set(segment.id, segment)
      const changed = this.updateState(segment, animate)
      if (changed) this.rewindHead(segment.id)
      const index = this.orderedIndices.get(segment.id)
      if (!orderChanged && index !== undefined) this.ordered[index] = segment
      const updated = this.states.get(segment.id)!
      if (wasComplete && !this.isComplete(updated)) reopened.add(segment.id)
    }
    if (orderChanged) this.rebuildOrder()
    if (!this.enabled) this.adoptAll(segments.map(segment => segment.id))
    else { this.rehideSuccessors(reopened); this.queuePump() }
    this.trimLedger()
  }

  /** Apply localized source insertions, changes, or removals. */
  patch(owner: string, upserts: readonly PlaybackSegment[], removals: readonly string[], animate: boolean): void {
    if (this.disposed) return
    let owned = this.owners.get(owner)
    if (owned === undefined) {
      this.owners.set(owner, owned = new Map())
      this.ownerOrdinals.set(owner, ++this.nextOwnerOrdinal)
    }
    const touched = new Set<string>(removals)
    for (const source of upserts) touched.add(source.id)
    if (touched.size === 0) return
    for (const id of removals) {
      owned.delete(id)
      this.removeSourceOwner(id, owner)
    }
    for (const source of upserts) {
      this.addSourceOwner(source.id, owner)
      owned.set(source.id, {
        id: source.id,
        order: [...source.order],
        text: source.text,
        sealed: source.sealed,
        hidden: source.hidden === true,
        awaitPresentation: source.awaitPresentation === true,
        ...(source.generation === undefined ? {} : { generation: source.generation }),
        ...(source.baselineChars === undefined ? {} : { baselineChars: source.baselineChars }),
      })
    }

    const reopened = new Set<string>()
    let activeChanged = false
    let orderChanged = false
    const inserted: PlaybackSegment[] = []
    const removed: string[] = []
    for (const id of touched) {
      let nextOwner: string | undefined
      let nextSegment: PlaybackSegment | undefined
      for (const candidate of this.sourceOwners.get(id) ?? []) {
        const segment = this.owners.get(candidate)?.get(id)
        if (segment !== undefined && (nextOwner === undefined
          || this.ownerOrdinals.get(candidate)! > this.ownerOrdinals.get(nextOwner)!)) {
          nextOwner = candidate
          nextSegment = segment
        }
      }
      const previousOwner = this.activeOwners.get(id)
      const previousSegment = this.active.get(id)
      if (previousSegment !== undefined && nextSegment !== undefined && !sameOrder(previousSegment.order, nextSegment.order)) {
        orderChanged = true
      }
      if (nextOwner === undefined || nextSegment === undefined) {
        if (previousSegment !== undefined) {
          this.active.delete(id)
          this.activeOwners.delete(id)
          this.dirtyDisplays.add(id)
          activeChanged = true
          removed.push(id)
        }
        continue
      }
      if (previousOwner !== nextOwner || previousSegment === undefined) activeChanged = true
      if (previousSegment === undefined) {
        this.dirtyDisplays.add(id)
        inserted.push(nextSegment)
      }
      this.activeOwners.set(id, nextOwner)
      this.active.set(id, nextSegment)
      const previous = this.states.get(id)
      const wasComplete = previous !== undefined && this.isComplete(previous)
      const stateChanged = this.updateState(nextSegment, nextOwner === owner ? animate : true)
      const updated = this.states.get(id)!
      if ((previousSegment === undefined || wasComplete) && !this.isComplete(updated)) reopened.add(id)
      if (this.activeOwners.get(id) === nextOwner) {
        const index = this.orderedIndices.get(id)
        if (index !== undefined) this.ordered[index] = nextSegment
      }
      if (stateChanged || previousSegment === undefined || previousOwner !== nextOwner) this.rewindHead(id)
    }
    if (activeChanged) this.ledgerNeedsTrim = true
    if (orderChanged) this.rebuildOrder()
    else {
      for (const id of removed) this.removeOrdered(id)
      for (const segment of inserted) this.insertOrdered(segment)
    }
    if (!this.enabled) this.adoptAll(touched)
    else { this.rehideSuccessors(reopened); this.queuePump() }
    this.trimLedger()
  }

  /** Only an entered source in the same generation can release its presentation barrier. */
  acknowledgePresentation(id: string, generation?: string | number): void {
    if (this.disposed || !this.active.has(id)) return
    const state = this.states.get(id)
    if (!state?.entered || !state.presentationPending || state.generation !== generation) return
    this.clearPresentation(id, state)
    this.queuePump()
  }

  remove(owner: string): void {
    if (this.disposed) return
    const owned = this.owners.get(owner)
    if (owned === undefined) return
    for (const id of owned.keys()) this.removeSourceOwner(id, owner)
    this.owners.delete(owner)
    this.ownerOrdinals.delete(owner)
    this.reconcileActive(owned.keys())
    this.queuePump()
    this.trimLedger()
  }

  /** Runtime configuration preserves each source's current reveal position. */
  configure(configuration: PlaybackConfiguration): void {
    if (this.disposed || !this.applyConfiguration(configuration)) return
    this.cancelPendingFrame()
    this.resetClock()
    this.queuePump()
  }

  /** Synchronize per-frame shared backpressure without publishing a snapshot. */
  setRevealScale(scale: number): void {
    if (this.disposed || !Number.isFinite(scale)) return
    this.revealScale = Math.min(1, Math.max(0.05, scale))
  }

  setEnabled(enabled: boolean): void {
    if (this.disposed || this.enabled === enabled) return
    this.enabled = enabled
    if (!enabled) {
      for (const [id, state] of this.states) this.clearPresentation(id, state)
      this.queuePublish()
    }
    if (enabled) {
      this.queuePump()
    } else {
      this.adoptAll()
    }
  }

  /**
   * Re-arm the clock after a page/native lifecycle pause.
   *
   * WebView can stop delivering a queued RAF while retaining its numeric
   * handle.  In that state the normal `frame !== undefined` guard treats the
   * queue as alive forever, so later stream updates never schedule another
   * callback.  Cancelling the stale handle and rebuilding the pump is safe for
   * both a real pending callback and a callback that was already discarded by
   * the host.
   */
  wake(): void {
    if (this.disposed) return
    this.cancelPendingFrame()
    this.resetClock()
    if (this.enabled) this.queuePump()
    else this.queuePublish()
  }

  /** Disable once across all sources; later edits adopt only their touched IDs. */
  private adoptAll(ids: Iterable<string> = this.active.keys()): void {
    this.cancelPendingFrame()
    this.resetClock()
    for (const id of ids) {
      if (!this.active.has(id)) continue
      const state = this.states.get(id)!
      this.clearPresentation(id, state)
      this.enterState(id, state)
      this.consumeTo(id, state, state.points.length)
      state.fraction = 0
    }
    this.queuePublish()
  }

  /** Catch up in order, but never cross an unsealed protocol boundary. */
  fastForward(): void {
    if (this.disposed) return
    this.cancelPendingFrame()
    this.resetClock()
    for (const segment of this.ordered) {
      const state = this.states.get(segment.id)!
      this.clearPresentation(segment.id, state)
      this.enterState(segment.id, state)
      this.consumeTo(segment.id, state, state.points.length)
      state.fraction = 0
      if (!state.sealed) break
    }
    this.queuePublish()
    if (this.enabled) this.queuePump()
  }

  dispose(): void {
    if (this.disposed) return
    this.disposed = true
    this.cancelPendingFrame()
    this.resetClock()
    this.owners.clear()
    this.sourceOwners.clear()
    this.ownerOrdinals.clear()
    this.active.clear()
    this.activeOwners.clear()
    this.ordered = []
    this.orderedIndices.clear()
    this.headIndex = 0
    this.dirtyDisplays.clear()
    this.states.clear()
    this.displays.clear()
    this.listeners.clear()
    this.changeListeners.clear()
    this.sourceListeners.clear()
  }

  private applyConfiguration(configuration: PlaybackConfiguration): boolean {
    let changed = false
    if (Number.isFinite(configuration.charsPerSecond) && configuration.charsPerSecond! > 0
      && this.charsPerSecond !== configuration.charsPerSecond) {
      this.charsPerSecond = configuration.charsPerSecond!
      changed = true
    }
    if (Number.isFinite(configuration.maxLagChars)) {
      const maxLagChars = Math.max(DEFAULT_MAX_LAG_CHARS, Math.ceil(configuration.maxLagChars!))
      if (this.maxLagChars !== maxLagChars) {
        this.maxLagChars = maxLagChars
        changed = true
      }
    }
    if (configuration.tuning) {
      for (const key of Object.keys(DEFAULT_STREAM_DEBUG_TUNING) as (keyof StreamDebugTuning)[]) {
        const value = configuration.tuning[key]
        if (key === 'maxFrameDeltaMs' && value !== undefined
          && (!Number.isInteger(value) || value < 16 || value > 1000)) continue
        const permitsZero = key === 'queuePressure' || key === 'runwayPx' || key === 'reserveResponseMs'
        if (value !== undefined && Number.isFinite(value) && (permitsZero ? value >= 0 : value > 0)
          && this.tuning[key] !== value) {
          this.tuning[key] = value
          changed = true
        }
      }
    }
    return changed
  }

  private updateState(segment: PlaybackSegment, animate: boolean): boolean {
    let state = this.states.get(segment.id)
    const awaitPresentation = segment.awaitPresentation === true
    if (state !== undefined && state.generation === segment.generation && state.animate === animate
      && state.text === segment.text && state.sealed === segment.sealed
      && state.hidden === (segment.hidden === true) && state.awaitPresentation === awaitPresentation
      && state.baselineChars === segment.baselineChars) {
      state.touched = ++this.touchSequence
      return false
    }
    const previousText = state?.text
    const unchangedText = state !== undefined && state.text === segment.text
    const previousDisplay = state?.displayText
    const previousEntered = state?.entered
    const previousPending = state === undefined ? undefined : !this.isComplete(state)
    const previousPointLength = state?.points.length ?? 0
    const wasHidden = state?.hidden ?? false
    const appended = state !== undefined && !unchangedText && appendPoints(state.points, state.text, segment.text)
    const nextPoints = state === undefined || (!unchangedText && !appended) ? Array.from(segment.text) : state.points
    const presentationPending = this.enabled && animate && !segment.hidden && segment.awaitPresentation === true
    if (state === undefined) {
      state = {
        generation: segment.generation,
        animate,
        text: segment.text,
        points: nextPoints,
        displayText: '',
        consumed: 0,
        sealed: segment.sealed,
        hidden: segment.hidden === true,
        entered: false,
        entryBaseline: segment.baselineChars !== undefined,
        awaitPresentation,
        baselineChars: segment.baselineChars,
        presentationPending,
        fraction: 0,
        touched: ++this.touchSequence,
      }
      this.states.set(segment.id, state)
      this.ledgerNeedsTrim = true
    } else {
      // A boundary can reopen while the same source keeps growing. Retain its
      // visible prefix; a new generation still resets even identical text, and
      // a non-prefix reopen remains a retry for sources without generation IDs.
      const retry = state.generation !== segment.generation
        || (state.sealed && !segment.sealed && !unchangedText && !appended)
      if (retry) {
        this.cancelPendingFrame()
        this.resetClock()
        state.consumed = 0
        state.displayText = ''
        state.entered = false
        state.presentationPending = presentationPending
        state.fraction = 0
      } else if (!unchangedText) {
        if (appended) {
          state.consumed = Math.min(state.consumed, previousPointLength)
          if (state.entered && state.consumed === previousPointLength
            && isHighSurrogate(state.text.charCodeAt(state.text.length - 1))
            && isLowSurrogate(segment.text.charCodeAt(state.text.length))) {
            // The last displayed standalone surrogate now belongs to a whole
            // point. Repair that glyph without replaying the preceding text.
            state.displayText = state.displayText.slice(0, -1) + nextPoints[previousPointLength - 1]!
          }
        } else if (state.generation !== undefined && !state.sealed && segment.sealed
          && isFinalNewlineTrim(state.text, segment.text)) {
          // Responses final snapshots omit the separator after the last summary.
          // Preserve the shown prefix, but keep any unshown body in the queue.
          state.consumed = Math.min(state.consumed, nextPoints.length)
          state.displayText = state.entered ? nextPoints.slice(0, state.consumed).join('') : ''
        } else if (state.sealed && state.consumed >= previousPointLength) {
          // A replacement of completed history is adopted without replaying it.
          state.consumed = nextPoints.length
          state.displayText = state.entered ? segment.text : ''
        } else {
          state.consumed = 0
          state.displayText = ''
          state.fraction = 0
        }
      }
      state.generation = segment.generation
      state.animate = animate
      state.text = segment.text
      state.points = nextPoints
      state.sealed = segment.sealed
      state.hidden = segment.hidden === true
      state.entryBaseline = segment.baselineChars !== undefined
      state.awaitPresentation = awaitPresentation
      state.baselineChars = segment.baselineChars
      state.touched = ++this.touchSequence
    }

    if (!presentationPending) this.clearPresentation(segment.id, state)
    this.applyImmediateState(segment.id, state)
    if (!state.hidden && wasHidden && !state.entered) {
      state.consumed = 0
      state.displayText = ''
      state.fraction = 0
    }
    if (segment.baselineChars !== undefined && Number.isFinite(segment.baselineChars)) {
      const baseline = Math.max(0, Math.min(nextPoints.length, Math.floor(segment.baselineChars)))
      const completeBaseline = baseline === nextPoints.length
      if (baseline > 0 || completeBaseline) {
        // Entry history is already visible. Only its live suffix takes part in
        // the reveal clock, and repeated baselines never roll progress back.
        state.consumed = Math.max(state.consumed, baseline)
        state.entered = true
        state.displayText = nextPoints.slice(0, state.consumed).join('')
        if (completeBaseline) this.clearPresentation(segment.id, state)
      }
    }
    const nextPending = !this.isComplete(state)
    if (previousText !== state.text || previousDisplay !== state.displayText || previousEntered !== state.entered
      || previousPending !== nextPending || previousText === undefined) {
      this.dirtyDisplays.add(segment.id)
    }
    return true
  }

  private applyImmediateState(_id: string, state: SegmentState): void {
    if (!state.animate) {
      state.entered = true
      state.consumed = state.points.length
      state.displayText = state.text
      state.fraction = 0
    } else if (state.hidden) {
      state.consumed = state.points.length
      if (state.entered) state.displayText = state.text
      state.fraction = 0
    }
  }

  private rehideSuccessors(reopened: ReadonlySet<string>): void {
    if (reopened.size === 0) return
    let index = this.ordered.length
    for (const id of reopened) {
      const position = this.orderedIndices.get(id)
      const state = this.states.get(id)
      if (position !== undefined && state !== undefined && !this.isComplete(state)) index = Math.min(index, position)
    }
    if (index === this.ordered.length) return
    for (const segment of this.ordered.slice(index + 1)) {
      const state = this.states.get(segment.id)!
      // A reasoning summary and its body share one source cursor. The preview
      // may be replaced when the native row folds/unfolds; never rewind that
      // body's already visible snapshot while the summary generation changes.
      const summaryBase = [...reopened].find(id => id.endsWith(':summary'))?.slice(0, -':summary'.length)
      if (summaryBase !== undefined && segment.id === summaryBase) continue
      if (!state.entered || state.entryBaseline || !state.animate || !this.isComplete(state)) continue
      // Keep consumed progress: a previously shown successor returns whole as
      // soon as the reopened predecessor drains, without replaying old text.
      state.entered = false
      state.displayText = ''
      this.dirtyDisplays.add(segment.id)
    }
  }

  private addSourceOwner(id: string, owner: string): void {
    let owners = this.sourceOwners.get(id)
    if (owners === undefined) this.sourceOwners.set(id, owners = new Set())
    owners.add(owner)
  }

  private removeSourceOwner(id: string, owner: string): void {
    const owners = this.sourceOwners.get(id)
    owners?.delete(owner)
    if (owners?.size === 0) this.sourceOwners.delete(id)
  }

  /** Tail insertion touches one index; interior edits update only their shifted suffix. */
  private insertOrdered(segment: PlaybackSegment): void {
    let low = 0
    let high = this.ordered.length
    const compare = (other: PlaybackSegment): number =>
      compareOrder(other.order, segment.order) || other.id.localeCompare(segment.id)
    if (high > 0 && compare(this.ordered[high - 1]!) < 0) low = high
    while (low < high) {
      const middle = (low + high) >>> 1
      if (compare(this.ordered[middle]!) < 0) low = middle + 1
      else high = middle
    }
    this.ordered.splice(low, 0, segment)
    for (let index = low; index < this.ordered.length; index++) this.orderedIndices.set(this.ordered[index]!.id, index)
    this.headIndex = Math.min(this.headIndex, low)
  }

  private removeOrdered(id: string): void {
    const position = this.orderedIndices.get(id)
    if (position === undefined) return
    this.ordered.splice(position, 1)
    this.orderedIndices.delete(id)
    for (let index = position; index < this.ordered.length; index++) this.orderedIndices.set(this.ordered[index]!.id, index)
    this.headIndex = Math.min(this.headIndex, position)
  }

  /** Reconcile membership only; upsert has already updated shared source state. */
  private reconcileActive(ids: Iterable<string>): void {
    const removed: string[] = []
    const inserted: PlaybackSegment[] = []
    for (const id of ids) {
      let nextOwner: string | undefined
      let nextSegment: PlaybackSegment | undefined
      for (const candidate of this.sourceOwners.get(id) ?? []) {
        if (nextOwner !== undefined && this.ownerOrdinals.get(candidate)! < this.ownerOrdinals.get(nextOwner)!) continue
        const segment = this.owners.get(candidate)?.get(id)
        if (segment !== undefined) { nextOwner = candidate; nextSegment = segment }
      }
      const previous = this.active.get(id)
      if (nextOwner === undefined || nextSegment === undefined) {
        if (previous === undefined) continue
        this.active.delete(id)
        this.activeOwners.delete(id)
        this.dirtyDisplays.add(id)
        this.ledgerNeedsTrim = true
        removed.push(id)
        continue
      }
      this.active.set(id, nextSegment)
      this.activeOwners.set(id, nextOwner)
      if (previous === undefined) {
        this.dirtyDisplays.add(id)
        this.ledgerNeedsTrim = true
        inserted.push(nextSegment)
      } else if (!sameOrder(previous.order, nextSegment.order)) {
        removed.push(id)
        inserted.push(nextSegment)
      } else {
        const index = this.orderedIndices.get(id)
        if (index !== undefined) this.ordered[index] = nextSegment
      }
    }
    // Remove from the tail first, so departing multi-block owners never rewrite
    // indices for their own other departing blocks. Sorted additions then use
    // the constant-work tail path for the normal chronological Flow mount.
    removed.sort((left, right) => this.orderedIndices.get(right)! - this.orderedIndices.get(left)!)
    for (const id of removed) this.removeOrdered(id)
    inserted.sort((left, right) => compareOrder(left.order, right.order) || left.id.localeCompare(right.id))
    for (const segment of inserted) this.insertOrdered(segment)
  }

  private rebuildOrder(): void {
    this.ordered = [...this.active.values()].sort((left, right) =>
      compareOrder(left.order, right.order) || left.id.localeCompare(right.id))
    this.orderedIndices.clear()
    for (let index = 0; index < this.ordered.length; index++) {
      this.orderedIndices.set(this.ordered[index]!.id, index)
    }
    this.headIndex = 0
  }

  private rewindHead(id: string): void {
    const index = this.orderedIndices.get(id)
    if (index !== undefined && index < this.headIndex) this.headIndex = index
  }

  private isComplete(state: SegmentState): boolean {
    return state.entered && state.consumed >= state.points.length && state.sealed
      && !state.presentationPending
  }

  private clearPresentation(id: string, state: SegmentState): void {
    if (!state.presentationPending) return
    state.presentationPending = false
    this.dirtyDisplays.add(id)
  }

  private enterState(id: string, state: SegmentState): void {
    if (state.entered) return
    state.entered = true
    state.displayText = state.points.slice(0, state.consumed).join('')
    this.dirtyDisplays.add(id)
  }

  private consumeTo(id: string, state: SegmentState, consumed: number): void {
    if (consumed <= state.consumed) return
    const previous = state.consumed
    state.consumed = consumed
    if (state.entered) state.displayText += state.points.slice(previous, consumed).join('')
    this.dirtyDisplays.add(id)
  }

  private queuePump(): void {
    if (this.pumpQueued || this.disposed) return
    this.pumpQueued = true
    queueMicrotask(() => {
      this.pumpQueued = false
      if (this.disposed) return
      this.pump()
    })
  }

  private pump(): void {
    let index = this.firstIncompleteIndex()
    while (index < this.ordered.length) {
      const segment = this.ordered[index]!
      const state = this.states.get(segment.id)!
      if (this.isComplete(state)) {
        index++
        continue
      }
      if (state.hidden) {
        this.enterState(segment.id, state)
        this.consumeTo(segment.id, state, state.points.length)
        if (state.sealed) {
          index++
          continue
        }
        break
      }
      // A rehidden successor retains its consumed prefix. Readmit it at the
      // head even when no characters remain to schedule another frame.
      if (state.consumed >= state.points.length) {
        this.enterState(segment.id, state)
        if (this.isComplete(state)) {
          index++
          continue
        }
      }
      break
    }
    this.headIndex = index
    this.queuePublish()
    this.ensureFrame()
  }

  private ensureFrame(): void {
    const head = this.firstIncomplete()
    const state = head ? this.states.get(head.id)! : undefined
    const needsFrame = this.enabled && state !== undefined && !state.hidden
      && state.consumed < state.points.length
    if (!needsFrame) {
      if (this.frame !== undefined) this.cancelPendingFrame()
      this.resetClock()
      return
    }
    if (this.frame !== undefined) return
    if (this.lastFrameTime === undefined) this.lastFrameTime = this.now()
    const token = ++this.frameToken
    this.frame = this.requestFrame(() => {
      if (token !== this.frameToken) return
      this.onFrame()
    })
  }

  private onFrame(): void {
    this.frame = undefined
    if (this.disposed || !this.enabled) return
    const timestamp = this.now()
    const previous = this.lastFrameTime ?? timestamp
    const elapsed = Math.max(0, timestamp - previous)
    this.lastFrameTime = timestamp
    let index = this.firstIncompleteIndex()
    const head = this.ordered[index]
    const headState = head ? this.states.get(head.id)! : undefined
    const backlog = headState ? headState.points.length - headState.consumed : 0
    const pressure = 1 + Math.min(1, backlog / this.maxLagChars) * this.tuning.queuePressure
    const cps = Math.min(
      this.tuning.maxRevealCps,
      this.charsPerSecond * this.tuning.revealScale * this.revealScale * pressure,
    )
    const accumulated = Math.min(this.maxLagChars, this.wholeChars + Math.min(elapsed, this.tuning.maxFrameDeltaMs) * cps / 1000)
    let budget = Math.min(Math.max(1, Math.floor(this.tuning.cadenceClamp)), Math.floor(accumulated))
    // Clamp whole-character debt away, preserving only sub-character cadence.
    this.wholeChars = accumulated % 1

    const ordered = this.ordered
    while (index < ordered.length) {
      const segment = ordered[index]!
      const state = this.states.get(segment.id)!
      if (this.isComplete(state)) {
        index++
        continue
      }
      if (state.hidden) {
        this.enterState(segment.id, state)
        this.consumeTo(segment.id, state, state.points.length)
        if (state.sealed) {
          index++
          continue
        }
        break
      }
      this.enterState(segment.id, state)
      if (state.points.length === 0) {
        if (this.isComplete(state)) {
          index++
          continue
        }
        break
      }
      if (budget <= 0) break
      const amount = Math.min(budget, state.points.length - state.consumed)
      this.consumeTo(segment.id, state, state.consumed + amount)
      budget -= amount
      if (this.isComplete(state)) {
        index++
        continue
      }
      // An open source remains a protocol barrier even after all current text is visible.
      break
    }

    this.headIndex = index
    this.pump()
  }

  private firstIncomplete(): PlaybackSegment | undefined {
    return this.ordered[this.firstIncompleteIndex()]
  }

  private firstIncompleteIndex(): number {
    let index = Math.min(this.headIndex, this.ordered.length)
    while (index < this.ordered.length) {
      const segment = this.ordered[index]!
      if (!this.isComplete(this.states.get(segment.id)!)) break
      index++
    }
    this.headIndex = index
    return index
  }

  private cancelPendingFrame(): void {
    this.frameToken++
    if (this.frame === undefined) return
    this.cancelFrame(this.frame)
    this.frame = undefined
  }

  private resetClock(): void {
    this.lastFrameTime = undefined
    this.wholeChars = 0
  }

  private queuePublish(): void {
    if (this.publishQueued || this.disposed || this.dirtyDisplays.size === 0) return
    this.publishQueued = true
    queueMicrotask(() => {
      this.publishQueued = false
      if (this.disposed) return
      const dirty = [...this.dirtyDisplays]
      this.dirtyDisplays.clear()
      let changed = false
      for (const id of dirty) {
        const segment = this.active.get(id)
        const state = this.states.get(id)
        const next = segment && state
          ? {
              text: state.entered ? state.displayText : '',
              entered: state.entered,
              pending: !this.isComplete(state),
            }
          : EMPTY_DISPLAY
        const previous = this.displays.get(id) ?? EMPTY_DISPLAY
        if (previous.text === next.text && previous.entered === next.entered && previous.pending === next.pending) {
          if (!segment || !state) this.displays.delete(id)
          continue
        }
        if (segment && state) this.displays.set(id, next)
        else this.displays.delete(id)
        changed = true
      }
      if (changed) {
        this.revision++
        for (const listener of [...this.listeners]) listener()
      }
      // A source can be dirty because its native host text changed while the
      // displayed prefix stayed equal. DOM bridges still need that source ID
      // so they can restore the prefix without touching unrelated nodes.
      const routed = new Map<SourceSubscription, string[]>()
      for (const id of dirty) {
        for (const subscription of this.sourceListeners.get(id) ?? []) {
          if (!subscription.active) continue
          const ids = routed.get(subscription) ?? []
          ids.push(id)
          routed.set(subscription, ids)
        }
      }
      for (const [subscription, ids] of routed) {
        if (this.disposed) return
        if (!subscription.active) continue
        const currentIds = ids.filter(id => subscription.ids.has(id))
        if (currentIds.length > 0) subscription.listener(currentIds)
      }
      for (const listener of [...this.changeListeners]) listener(dirty)
    })
  }

  private trimLedger(): void {
    if (!this.ledgerNeedsTrim) return
    this.ledgerNeedsTrim = false
    // Text updates touch active states only, so neither the inactive candidates
    // nor their LRU order changes until membership changes or a state is added.
    // Avoid rescanning a large all-active history on every streaming delta.
    if (this.states.size <= LEDGER_LIMIT || this.states.size === this.active.size) return
    const active = new Set(this.active.keys())
    const candidates = [...this.states.entries()]
      .filter(([id]) => !active.has(id))
      .sort((left, right) => left[1].touched - right[1].touched)
    for (const [id] of candidates) {
      if (this.states.size <= LEDGER_LIMIT) break
      this.states.delete(id)
    }
  }
}
