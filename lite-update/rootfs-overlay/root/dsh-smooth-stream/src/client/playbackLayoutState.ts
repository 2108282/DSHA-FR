const GROUP = '[data-step-process-content][data-chat-flow]'
const SLOT = 'conversation.chat.node'
const EMPTY = 'data-chat-empty'
const STEERING = 'data-chat-steering-batch'

type Classes = { projectionAnchor: string; atomicHost: string }
type EmptyKind = 'assistant' | 'atomic'
type Mark = { original: string | null; current: string | null }
type Marks = Map<Element, Map<string, Mark>>
type Tracked = {
  element: Element
  ancestors: Node[]
  kind: 'item' | 'group'
  marks: Marks
}
type Item = Tracked & {
  kind: 'item'
  targets: Set<Node>
  texts: Map<CharacterData, boolean>
  classes: Map<Element, { name: string; present: boolean }[]>
  observer?: MutationObserver
}

/** Cache only the shallow empty shapes used by the native conversation layout.
 * Deep Markdown mutations do not invalidate these shapes or scan older seats. */
export function observePlaybackLayout(flow: HTMLElement, classes: Classes): () => void {
  const items = new Map<Element, Item>()
  const groups = new Map<Element, Tracked>()
  const descendants = new WeakMap<Node, Set<Tracked>>()
  const dependants = new WeakMap<Node, Set<Item>>()
  const flowMarks: Marks = new Map()
  let disposed = false

  function mark(marks: Marks, element: Element, name: string, value: string | null) {
    const current = element.getAttribute(name)
    if (current === value) return
    let attributes = marks.get(element)
    if (!attributes) marks.set(element, attributes = new Map())
    const previous = attributes.get(name)
    if (previous) previous.current = value
    else attributes.set(name, { original: current, current: value })
    if (value === null) element.removeAttribute(name)
    else element.setAttribute(name, value)
  }

  function restoreElement(marks: Marks, element: Element) {
    for (const [name, { original, current }] of marks.get(element) ?? []) {
      if (element.getAttribute(name) !== current || current === original) continue
      if (original === null) element.removeAttribute(name)
      else element.setAttribute(name, original)
    }
    marks.delete(element)
  }

  function restore(marks: Marks) {
    for (const element of marks.keys()) restoreElement(marks, element)
  }

  function unindex(record: Tracked) {
    for (const ancestor of record.ancestors) descendants.get(ancestor)?.delete(record)
    record.ancestors = []
  }

  function index(record: Tracked) {
    unindex(record)
    for (let node: Node | null = record.element; node; node = node.parentNode) {
      let tracked = descendants.get(node)
      if (!tracked) descendants.set(node, tracked = new Set())
      tracked.add(record)
      record.ancestors.push(node)
      if (node === flow) break
    }
  }

  function clearDependencies(item: Item) {
    item.observer?.disconnect()
    for (const target of item.targets) dependants.get(target)?.delete(item)
    item.targets.clear()
    item.texts.clear()
    item.classes.clear()
  }

  function structural(item: Item, element: Element) {
    if (item.targets.has(element)) return
    item.targets.add(element)
    let affected = dependants.get(element)
    if (!affected) dependants.set(element, affected = new Set())
    affected.add(item)
  }

  function nativeEmpty(item: Item, element: Element): boolean {
    structural(item, element)
    if (element.childElementCount !== 0) return false
    let empty = true
    for (const node of element.childNodes) {
      if (node.nodeType !== 3 && node.nodeType !== 4) continue
      const text = node as CharacterData
      const nonempty = text.data.length !== 0
      item.texts.set(text, nonempty)
      if (nonempty) empty = false
    }
    return empty
  }

  function classDependency(item: Item, element: Element, name: string): boolean {
    const present = element.classList.contains(name)
    const watched = item.classes.get(element)
    if (watched) watched.push({ name, present })
    else item.classes.set(element, [{ name, present }])
    return present
  }

  function retainedEmpty(item: Item, slot: Element): EmptyKind | null {
    const last = slot.lastElementChild
    if (!last) return null
    if (slot.childElementCount === 1
      && classDependency(item, last, classes.atomicHost)
      && nativeEmpty(item, last)) return 'atomic'

    const anchor = last.previousElementSibling
    if (last.tagName !== 'DIV' || !anchor
      || !classDependency(item, anchor, classes.projectionAnchor)) return null
    structural(item, last)
    const body = last.firstElementChild
    if (last.childElementCount !== 1 || body?.tagName !== 'DIV') return null
    structural(item, body)
    const blocks = Array.from(body.children)
    if (blocks.some(block => block.tagName !== 'DIV')) return null
    // The old selector deliberately tests element children, ignoring body text.
    let empty = true
    for (const block of blocks) if (!nativeEmpty(item, block)) empty = false
    return empty ? 'assistant' : null
  }

  function evaluate(item: Item) {
    clearDependencies(item)
    // Native empty seats need no descendant watches. Read the current slot
    // afresh when Chat clears the mark, even if its contents changed meanwhile.
    const hostEmpty = item.element.hasAttribute(EMPTY)
    let empty = hostEmpty || nativeEmpty(item, item.element)
    let retained: EmptyKind | null = null
    let steering = item.element.hasAttribute(STEERING)
    const slots = new Set<Element>()
    for (const child of hostEmpty ? [] : item.element.children) {
      if (child.getAttribute('data-slot') !== SLOT) continue
      slots.add(child)
      if (nativeEmpty(item, child)) empty = true
      const kind = retainedEmpty(item, child)
      if (kind) {
        empty = true
        if (retained !== 'assistant') retained = kind
      }
      mark(item.marks, child, 'data-smooth-empty', kind)
      // Before 0.4.0-alpha.2 only a direct bubble carried the batch mark.
      if (steering) continue
      for (const content of child.children) {
        if (content.hasAttribute(STEERING)) { steering = true; break }
      }
    }
    // A replaced native slot must not retain a marker on its detached element.
    for (const element of item.marks.keys()) {
      if (element !== item.element && !slots.has(element)) {
        restoreElement(item.marks, element)
      }
    }
    mark(item.marks, item.element, 'data-smooth-layout-item', empty ? 'empty' : 'content')
    mark(item.marks, item.element, 'data-smooth-empty', retained)
    mark(item.marks, item.element, 'data-smooth-steering', steering ? '' : null)
    if (!item.texts.size && !item.classes.size) return
    item.observer ??= new MutationObserver(records => {
      if (disposed || items.get(item.element) !== item) return
      const changed = records.some(record => {
        if (record.type === 'characterData') {
          const text = record.target as CharacterData
          return item.texts.has(text) && item.texts.get(text) !== (text.data.length !== 0)
        }
        const target = record.target as Element
        return item.classes.get(target)?.some(watch => target.classList.contains(watch.name) !== watch.present)
      })
      if (changed) evaluate(item)
    })
    for (const text of item.texts.keys()) item.observer.observe(text, { characterData: true })
    for (const element of item.classes.keys()) {
      item.observer.observe(element, { attributes: true, attributeFilter: ['class'] })
    }
  }

  function isItem(element: Element): boolean {
    const parent = element.parentElement
    return parent === flow || Boolean(parent && parent !== flow
      && parent.matches(GROUP) && element.hasAttribute('data-chat-flow-key') && flow.contains(parent))
  }

  function addItem(element: Element) {
    if (items.has(element)) return
    const item: Item = {
      kind: 'item', element, ancestors: [], marks: new Map(), targets: new Set(),
      texts: new Map(), classes: new Map(),
    }
    items.set(element, item)
    index(item)
    evaluate(item)
  }

  function addGroup(element: Element) {
    if (groups.has(element)) return
    const group: Tracked = { kind: 'group', element, ancestors: [], marks: new Map() }
    groups.set(element, group)
    index(group)
    mark(group.marks, element, 'data-smooth-layout-group', '')
    for (const child of element.children) if (child.hasAttribute('data-chat-flow-key')) addItem(child)
  }

  function remove(record: Tracked) {
    unindex(record)
    if (record.kind === 'item') {
      const item = record as Item
      clearDependencies(item)
      items.delete(record.element)
    } else groups.delete(record.element)
    restore(record.marks)
  }

  function discover(element: Element) {
    if (!flow.contains(element)) return
    if (isItem(element)) addItem(element)
    if (element.matches(GROUP)) addGroup(element)
    if (!element.firstElementChild) return
    for (const group of element.querySelectorAll(GROUP)) addGroup(group)
  }

  mark(flowMarks, flow, 'data-smooth-layout', '')
  for (const element of flow.children) addItem(element)
  for (const group of flow.querySelectorAll(GROUP)) addGroup(group)

  const observer = new MutationObserver(records => {
    if (disposed) return
    const affected = new Set<Item>()
    const removed = new Set<Tracked>()
    const added = new Set<Element>()
    for (const record of records) {
      // Share the three native attribute names across the Flow. Resolve only
      // exact seat / direct slot / direct bubble relationships, never a deep
      // match in Markdown or an unrelated tool subtree.
      if (record.type === 'attributes') {
        const target = record.target as Element
        const parent = target.parentElement
        const seat = record.attributeName === 'data-slot' ? parent
          : record.attributeName === STEERING && parent?.getAttribute('data-slot') === SLOT
            ? parent.parentElement : target
        const item = seat && items.get(seat)
        if (item && (seat === target || !seat.hasAttribute(EMPTY))) affected.add(item)
        continue
      }
      for (const item of dependants.get(record.target) ?? []) affected.add(item)
      for (const node of record.removedNodes) {
        for (const tracked of descendants.get(node) ?? []) removed.add(tracked)
      }
      for (const node of record.addedNodes) if (node.nodeType === 1) added.add(node as Element)
    }
    for (const record of removed) {
      const remains = record.kind === 'item' ? isItem(record.element)
        : flow.contains(record.element) && record.element.matches(GROUP)
      if (remains) index(record)
      else remove(record)
    }
    for (const element of added) {
      // Nested additions in the same delivery are already covered by their root.
      let ancestor = element.parentElement
      while (ancestor && ancestor !== flow && !added.has(ancestor)) ancestor = ancestor.parentElement
      if (!ancestor || ancestor === flow) discover(element)
    }
    for (const item of affected) if (items.get(item.element) === item) evaluate(item)
  })
  observer.observe(flow, { childList: true, subtree: true, attributes: true,
    attributeFilter: ['data-slot', EMPTY, STEERING] })

  return () => {
    if (disposed) return
    disposed = true
    observer.disconnect()
    for (const item of items.values()) remove(item)
    for (const group of groups.values()) remove(group)
    restore(flowMarks)
  }
}
