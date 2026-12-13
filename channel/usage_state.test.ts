import { test, expect, beforeEach, afterEach } from 'bun:test'
import { mkdtempSync, rmSync, writeFileSync, chmodSync, mkdirSync, symlinkSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { parseMarker, readUsageState } from './usage_state'

let base = ''
let root = ''
beforeEach(() => {
  base = mkdtempSync(join(tmpdir(), 'vc-usage-'))
  root = join(base, '.visionclaude')
  mkdirSync(root, { mode: 0o700 })
})
afterEach(() => rmSync(base, { recursive: true, force: true }))

test('no marker means not suspended', () => {
  expect(readUsageState(root)).toEqual({ suspended: false, reason: null, reset_at: null })
})

test('legacy empty marker is an operator suspension', () => {
  writeFileSync(join(root, 'usage.suspended'), '')
  expect(readUsageState(root)).toEqual({ suspended: true, reason: 'operator', reset_at: null })
})

test('provider exhaustion carries an optional reported reset time', () => {
  expect(parseMarker('{"reason":"provider_exhausted"}')).toEqual({ suspended: true, reason: 'provider_exhausted', reset_at: null })
  expect(parseMarker('{"reason":"provider_exhausted","reset_at":"2026-12-13T05:00:00Z"}'))
    .toEqual({ suspended: true, reason: 'provider_exhausted', reset_at: '2026-12-13T05:00:00Z' })
  expect(parseMarker('{"reason":"operator"}')).toEqual({ suspended: true, reason: 'operator', reset_at: null })
})

test('malformed markers stay suspended as invalid_state', () => {
  for (const contents of ['garbage', '[]', 'null', '{"reason":"other"}', '{"reason":"operator","reset_at":"2026-12-13T05:00:00Z"}',
    '{"reason":"provider_exhausted","reset_at":"tomorrow"}', '{"reason":"provider_exhausted","reset_at":5}'])
    expect(parseMarker(contents)).toEqual({ suspended: true, reason: 'invalid_state', reset_at: null })
})

test('insecure state directory or linked marker fails closed', () => {
  symlinkSync(join(base, 'missing'), join(root, 'usage.suspended'))
  expect(readUsageState(root).reason).toBe('invalid_state')
  rmSync(join(root, 'usage.suspended'))
  chmodSync(root, 0o755)
  expect(readUsageState(root)).toEqual({ suspended: true, reason: 'invalid_state', reset_at: null })
  expect(readUsageState(join(base, 'absent')).suspended).toBe(true)
  chmodSync(root, 0o700)
  expect(readUsageState(root, 123456).reason).toBe('invalid_state')
  writeFileSync(join(root, 'usage.suspended'), 'x'.repeat(5000))
  expect(readUsageState(root).reason).toBe('invalid_state')
})
