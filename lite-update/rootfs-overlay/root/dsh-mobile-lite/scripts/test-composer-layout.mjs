// Static layout contracts; these checks do not replace a real browser layout test.
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const source = readFileSync(new URL('../src/client/styles/styles.ts', import.meta.url), 'utf8')
const css = source.match(/export const COMPOSER_AND_STATS_CSS = `([\s\S]*)`[\s;]*$/u)?.[1]
assert.ok(css, 'composer CSS template must be present')
const rules = Array.from(css.matchAll(/([^{}]+)\{([^{}]*)\}/gu), ([, selector, body]) => ({ selector: selector.trim(), body }))
const row = '[data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"])'
const tools = row + ' > [class*="_tools"]'
const modes = tools + ' > [class*="_modes"]'
const upload = '[data-composer-card] [data-mobile-nav="file-upload"]'
function declarations(selector) {
  const matches = rules.filter(rule => rule.selector.endsWith(selector))
  assert.ok(matches.length, 'missing rule: ' + selector)
  return new Map(matches.flatMap(rule => Array.from(rule.body.matchAll(/^\s*([-\w]+)\s*:\s*([^;]+);/gmu), ([, key, value]) => [key, value.trim()])))
}

assert.equal(declarations(tools).get('flex'), '0 0 auto', 'left tools must not shrink before the host measures expanded model demand')
assert.equal(declarations(modes).get('flex'), '0 0 auto', 'permission container must reserve space before the upload button')
assert.equal(declarations(tools + ' > :not([class*="_add"])').get('flex-shrink'), '0', 'later sibling rules must not re-enable shrinking for permission or upload controls')
assert.equal(declarations(tools + ' > [class*="_add"]').get('flex'), 'none', 'command button must retain its hit area')
assert.equal(declarations(upload).get('flex'), '0 0 auto !important', 'upload must retain its own flex space')
assert.equal(declarations(upload).get('width'), '28px !important')
assert.equal(declarations(upload).get('min-width'), '28px !important')
assert.equal(declarations(upload).get('max-width'), '28px !important')
assert.equal(declarations(upload).get('margin'), '0 !important', 'upload must not be pulled over the permission button')
assert.equal(declarations(row + ' > [class*="_trailing"]:not([class*="_trailingActive"])').get('flex'), 'none', 'right controls must still expose expanded model demand')
assert.equal(declarations(row).get('flex-wrap'), 'nowrap', 'do not change the normal control row wrapping contract')
assert.equal(declarations(row + ':has([class*="_primary"] ~ [class*="_primary"])').get('flex-wrap'), 'wrap', 'preserve the two-primary-button fallback')
assert.ok(readFileSync(new URL('../lib/client.js', import.meta.url), 'utf8').includes(css), 'distributed client must contain the current composer CSS')
console.log('Composer layout contracts OK: command, permission and upload retain their space; host model-collapse demand stays measurable.')
