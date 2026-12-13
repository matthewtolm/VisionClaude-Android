// Pure VIN utilities (ISO 3779 structure, North American check-digit algorithm).
// No manufacturer database and no decoding: structure plus explicit uncertainty only.

export const MAX_IDENTIFIER_INPUT = 64

const TRANSLITERATION: Readonly<Record<string, number>> = {
  A: 1, B: 2, C: 3, D: 4, E: 5, F: 6, G: 7, H: 8,
  J: 1, K: 2, L: 3, M: 4, N: 5, P: 7, R: 9,
  S: 2, T: 3, U: 4, V: 5, W: 6, X: 7, Y: 8, Z: 9,
}
const WEIGHTS = [8, 7, 6, 5, 4, 3, 2, 10, 0, 9, 8, 7, 6, 5, 4, 3, 2] as const
/** Characters permitted in a 17-character VIN: digits and letters except I, O and Q. */
export const VIN_PATTERN = /^[A-HJ-NPR-Z0-9]{17}$/
// Position 10 codes in cycle order; each repeats every 30 years starting in 1980.
const YEAR_CODES = 'ABCDEFGHJKLMNPRSTVWXY123456789'

/** Uppercases and removes spaces and hyphens. Does not validate. */
export function normalizeVin(raw: string): string {
  return raw.toUpperCase().replace(/[\s-]+/g, '')
}

/** ISO 3779 transliteration value for one VIN character, or null when the character is not permitted. */
export function transliterate(char: string): number | null {
  if (/^[0-9]$/.test(char)) return Number(char)
  return TRANSLITERATION[char] ?? null
}

/** Computes the weighted position-9 check character ('0'–'9' or 'X'). Requires a structurally valid VIN. */
export function computeCheckDigit(vin: string): string {
  if (!VIN_PATTERN.test(vin)) throw new Error('Not a structurally valid 17-character VIN')
  let sum = 0
  for (let i = 0; i < 17; i++) sum += transliterate(vin[i])! * WEIGHTS[i]
  const remainder = sum % 11
  return remainder === 10 ? 'X' : String(remainder)
}

/** Both candidate model years for a position-10 code; empty when the code is not a model-year code. */
export function modelYearCandidates(code: string): number[] {
  const index = code.length === 1 ? YEAR_CODES.indexOf(code) : -1
  return index < 0 ? [] : [1980 + index, 2010 + index]
}

export type CheckDigitResult = {
  position_9: string
  computed: string
  status: 'match' | 'mismatch'
  note: string
}
export type VinInspection = {
  kind: 'vin17'
  normalized: string
  wmi: string
  vds: string
  vis: string
  check_digit: CheckDigitResult
  model_year: { code: string; candidates: number[]; note: string }
  notes: string[]
}
export type ManualInspection = {
  kind: 'manual'
  normalized: string
  length: number
  reason: string
  notes: string[]
}
export type IdentifierInspection = VinInspection | ManualInspection

const NO_DECODE_NOTE = 'No manufacturer decode is performed; make, model, plant and options must come from documentation or user confirmation.'

/**
 * Inspects an identifier. 17 permitted characters are analysed as a VIN; anything else is reported
 * as a manual identity (pre-1981 or non-standard serial) with no validation claims.
 */
export function inspectIdentifier(raw: string): IdentifierInspection {
  if (typeof raw !== 'string' || raw.length === 0 || raw.length > MAX_IDENTIFIER_INPUT)
    throw new Error('Identifier must be 1-' + MAX_IDENTIFIER_INPUT + ' characters')
  const normalized = normalizeVin(raw)
  if (normalized.length === 0) throw new Error('Identifier is empty after normalisation')
  if (!VIN_PATTERN.test(normalized)) {
    const reason = normalized.length !== 17
      ? 'Not 17 characters; treated as a manual identity (for example a pre-1981 or non-road serial).'
      : 'Contains characters not permitted in a 17-character VIN (I, O, Q or non-alphanumeric); treated as a manual identity.'
    return { kind: 'manual', normalized, length: normalized.length, reason, notes: ['No VIN validation, check digit or model year is claimed for manual identities.', NO_DECODE_NOTE] }
  }
  const computed = computeCheckDigit(normalized)
  const position9 = normalized[8]
  const matches = computed === position9
  const code = normalized[9]
  const candidates = modelYearCandidates(code)
  return {
    kind: 'vin17',
    normalized,
    wmi: normalized.slice(0, 3),
    vds: normalized.slice(3, 9),
    vis: normalized.slice(9),
    check_digit: {
      position_9: position9,
      computed,
      status: matches ? 'match' : 'mismatch',
      note: matches
        ? 'Check digit matches. This is evidence of a correctly transcribed VIN, not proof of authenticity.'
        : 'Check digit does not match. Possible transcription error, or a market that does not use position 9 as a check digit (common outside North America). Evidence only; confirm against the vehicle or documents.',
    },
    model_year: {
      code,
      candidates,
      note: candidates.length
        ? 'Position 10 repeats every 30 years; both candidates are possible. Confirm with documents, build plate or user. Some markets do not encode model year at position 10.'
        : 'Position 10 is not a standard model-year code; model year unknown.',
    },
    notes: [NO_DECODE_NOTE],
  }
}
