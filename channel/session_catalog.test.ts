import { test, expect } from 'bun:test'
import { pointerName, validPointerContents, SESSION_NAME } from './session_catalog'

test('pointer files map to conversation names', () => {
  expect(pointerName('repair.id')).toBe('repair')
  expect(pointerName('Engine_2-a.id')).toBe('Engine_2-a')
  expect(pointerName('x'.repeat(64) + '.id')).toBe('x'.repeat(64))
})
test('unexpected pointer file names are ignored', () => {
  for (const file of ['repair\\xid', 'repairxid', 'a.b.id', '.id', 'x'.repeat(65) + '.id', 'repair.tmp', '../x.id', 'repair.id.bak'])
    expect(pointerName(file)).toBeNull()
})
test('pointer contents must be a single UUID', () => {
  expect(validPointerContents('123e4567-e89b-12d3-a456-426614174000\n')).toBe(true)
  for (const contents of ['', 'not-a-uuid', '123e4567-e89b-12d3-a456-426614174000 extra'])
    expect(validPointerContents(contents)).toBe(false)
})
test('session names are bounded ASCII identifiers', () => {
  expect(SESSION_NAME.test('repair')).toBe(true)
  expect(SESSION_NAME.test('')).toBe(false)
  expect(SESSION_NAME.test('a b')).toBe(false)
})
