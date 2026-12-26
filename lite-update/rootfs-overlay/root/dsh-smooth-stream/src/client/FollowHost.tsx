import { useLayoutEffect, useRef, type ReactNode } from 'react'
import { useConversationFollow } from './teleprompterGlide.ts'
import css from './FollowHost.module.css'

/**
 * Document-flow host that owns conversation-port follow while `active`.
 * Shared by assistant blocks and every other Agent Chat row. `onGrowth` lets
 * generic wrapped renderers re-arm one glide when their DOM grows without
 * requiring a business-kind-specific lifecycle predicate.
 */
export function FollowHost({
  active,
  entrance = false,
  onEntranceSettled,
  onGrowth,
  entranceExtentRef,
  speedCpsRef,
  revealedCharsRef,
  revealScaleRef,
  predictive = true,
  predictiveRef,
  controlScroll = true,
  hostRef,
  externalHost = false,
  resolveHost,
  className,
  entranceActive,
  children,
}: {
  active: boolean
  entrance?: boolean
  onEntranceSettled?: (() => void) | undefined
  onGrowth?: ((deltaPx: number) => void) | undefined
  entranceExtentRef?: { current: number | null } | undefined
  speedCpsRef: { current: number }
  revealedCharsRef?: { current: number } | undefined
  revealScaleRef?: { current: number } | undefined
  predictive?: boolean
  predictiveRef?: { current: boolean } | undefined
  /** False leaves conversation bottom-follow to the Host. */
  controlScroll?: boolean
  hostRef?: { current: HTMLElement | null } | undefined
  /** Observe an official renderer root without inserting a wrapper around it. */
  externalHost?: boolean | undefined
  /** Resolve the native host after its sibling renderer has committed. */
  resolveHost?: (() => HTMLElement | null) | undefined
  children?: ReactNode
  className?: string | undefined
  /** Optional marker for a generic row's one-shot entrance animation. */
  entranceActive?: boolean | undefined
}) {
  const localRootRef = useRef<HTMLElement>(null)
  const rootRef = hostRef ?? localRootRef
  // This effect intentionally precedes useConversationFollow's layout effects:
  // the anchor and official sibling are committed before either hook reads it.
  useLayoutEffect(() => {
    if (externalHost) rootRef.current = resolveHost?.() ?? (resolveHost === undefined ? rootRef.current : null)
  })
  useConversationFollow(
    rootRef,
    active || entrance,
    speedCpsRef,
    revealScaleRef,
    predictive,
    entrance,
    onEntranceSettled,
    predictiveRef,
    entranceExtentRef,
    revealedCharsRef,
    controlScroll,
  )
  const onGrowthRef = useRef(onGrowth)
  onGrowthRef.current = onGrowth
  const watchesGrowth = onGrowth !== undefined
  useLayoutEffect(() => {
    if (!watchesGrowth || typeof ResizeObserver === 'undefined') return
    const root = rootRef.current
    if (root === null) return
    let previousHeight: number | null = null
    let pendingGrowth = 0
    let growthFrame: number | null = null
    const flushGrowth = (): void => {
      growthFrame = null
      if (pendingGrowth <= 0) return
      const delta = pendingGrowth
      pendingGrowth = 0
      onGrowthRef.current?.(delta)
    }
    const observer = new ResizeObserver(entries => {
      const measuredHeight = entries[0]?.contentRect.height
      if (measuredHeight === undefined || !Number.isFinite(measuredHeight)) return
      const nextHeight = measuredHeight
      if (previousHeight !== null && nextHeight > previousHeight + 0.5) {
        pendingGrowth += nextHeight - previousHeight
        if (growthFrame === null) growthFrame = requestAnimationFrame(flushGrowth)
      }
      previousHeight = nextHeight
    })
    observer.observe(root)
    return () => {
      observer.disconnect()
      if (growthFrame !== null) cancelAnimationFrame(growthFrame)
    }
  }, [rootRef, watchesGrowth])
  if (externalHost) return null
  const setLocalRoot = (element: HTMLDivElement | null): void => {
    if (hostRef === undefined) localRootRef.current = element
    else hostRef.current = element
  }
  return (
    <div
      ref={externalHost ? undefined : setLocalRoot}
      className={className === undefined ? css.follow : `${css.follow} ${className}`}
      data-entrance={entranceActive === undefined ? undefined : entranceActive ? 'active' : 'idle'}
    >
      {children}
    </div>
  )
}
