import { test, expect } from 'bun:test'
import { normalizeVin, transliterate, computeCheckDigit, modelYearCandidates, inspectIdentifier, VIN_PATTERN } from './vin'

test('normalisation uppercases and strips spaces and hyphens only', () => {
  expect(normalizeVin(' 1m8gdm9a-xkp 042788 ')).toBe('1M8GDM9AXKP042788')
  expect(normalizeVin('ab.c')).toBe('AB.C')
})

test('ISO 3779 transliteration table', () => {
  const expected: Record<string, number> = {
    A: 1, B: 2, C: 3, D: 4, E: 5, F: 6, G: 7, H: 8, J: 1, K: 2, L: 3, M: 4, N: 5, P: 7, R: 9,
    S: 2, T: 3, U: 4, V: 5, W: 6, X: 7, Y: 8, Z: 9,
  }
  for (const [char, value] of Object.entries(expected)) expect(transliterate(char)).toBe(value)
  for (let d = 0; d <= 9; d++) expect(transliterate(String(d))).toBe(d)
  for (const bad of ['I', 'O', 'Q', 'a', '-', '', 'AB']) expect(transliterate(bad)).toBeNull()
})

test('well-known valid check-digit vectors', () => {
  expect(computeCheckDigit('1M8GDM9AXKP042788')).toBe('X')
  expect(computeCheckDigit('11111111111111111')).toBe('1')
  expect(computeCheckDigit('1HGCM82633A004352')).toBe('3')
  for (const vin of ['1M8GDM9AXKP042788', '11111111111111111', '1HGCM82633A004352'])
    expect(inspectIdentifier(vin)).toMatchObject({ kind: 'vin17', check_digit: { status: 'match' } })
})

test('corrupted variants are reported as mismatches, not rejected', () => {
  for (const vin of ['1M8GDM9AXKP042789', '1M8GDM9A1KP042788', '21111111111111111', '1HGCM82643A004352']) {
    const result = inspectIdentifier(vin)
    expect(result.kind).toBe('vin17')
    if (result.kind !== 'vin17') throw new Error()
    expect(result.check_digit.status).toBe('mismatch')
    expect(result.check_digit.note).toContain('Evidence only')
    expect(result.normalized).toBe(vin)
  }
  expect((inspectIdentifier('1M8GDM9A1KP042788') as any).check_digit).toMatchObject({ position_9: '1', computed: 'X' })
})

test('structure: WMI, VDS, VIS', () => {
  const result = inspectIdentifier('1m8-gdm9axkp042788') as any
  expect(result).toMatchObject({ normalized: '1M8GDM9AXKP042788', wmi: '1M8', vds: 'GDM9AX', vis: 'KP042788' })
  // No manufacturer decode is invented.
  expect(result.make).toBeUndefined()
  expect(result.notes.join(' ')).toContain('No manufacturer decode')
})

test('model-year code returns both cycle candidates and never picks one', () => {
  expect(modelYearCandidates('A')).toEqual([1980, 2010])
  expect(modelYearCandidates('K')).toEqual([1989, 2019])
  expect(modelYearCandidates('Y')).toEqual([2000, 2030])
  expect(modelYearCandidates('1')).toEqual([2001, 2031])
  expect(modelYearCandidates('9')).toEqual([2009, 2039])
  for (const bad of ['U', 'Z', '0', 'I', 'O', 'Q', '', 'AA']) expect(modelYearCandidates(bad)).toEqual([])
  const result = inspectIdentifier('1M8GDM9AXKP042788') as any
  expect(result.model_year).toMatchObject({ code: 'K', candidates: [1989, 2019] })
  expect(result.model_year.year).toBeUndefined()
  const unknown = inspectIdentifier('1M8GDM9AXUP042788') as any
  expect(unknown.model_year.candidates).toEqual([])
})

test('every one of the 30 codes maps to distinct years in each cycle', () => {
  const seen = new Set<number>()
  for (const code of 'ABCDEFGHJKLMNPRSTVWXY123456789') {
    const [a, b] = modelYearCandidates(code)
    expect(b - a).toBe(30)
    seen.add(a)
  }
  expect([...seen].sort()).toEqual(Array.from({ length: 30 }, (_, i) => 1980 + i))
})

test('pre-1981 and non-standard serials become manual identities without validation claims', () => {
  for (const serial of ['124379N512345', '6R07F123456', 'ABC', '1M8GDM9AXKP04278O', '1M8GDM9AXKP0427.8']) {
    const result = inspectIdentifier(serial) as any
    expect(result.kind).toBe('manual')
    expect(result.check_digit).toBeUndefined()
    expect(result.model_year).toBeUndefined()
    expect(result.reason.length).toBeGreaterThan(0)
  }
  expect(VIN_PATTERN.test('1M8GDM9AXKP04278O')).toBe(false)
})

test('bounded input', () => {
  expect(() => inspectIdentifier('')).toThrow()
  expect(() => inspectIdentifier(' - ')).toThrow()
  expect(() => inspectIdentifier('A'.repeat(65))).toThrow()
  expect(() => computeCheckDigit('ABC')).toThrow()
})
