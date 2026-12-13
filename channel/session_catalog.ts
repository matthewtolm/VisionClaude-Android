// Pure helpers for the saved-conversation catalog; no I/O so they are unit testable.
export const SESSION_NAME = /^[A-Za-z0-9_-]{1,64}$/
const POINTER_FILE = /^[A-Za-z0-9_-]{1,64}\.id$/
const SESSION_UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

/** Returns the conversation name for a pointer file name such as `repair.id`, else null. */
export function pointerName(file: string): string | null {
  return POINTER_FILE.test(file) ? file.slice(0, -3) : null
}

/** True when pointer file contents hold exactly one session UUID (surrounding whitespace allowed). */
export function validPointerContents(contents: string): boolean {
  return SESSION_UUID.test(contents.trim())
}
