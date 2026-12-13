import { test, expect } from 'bun:test'
import { RequestBudget, readLimits } from './request_budget'

test('six requests per rolling minute', () => {
  let now = 0
  const budget = new RequestBudget(() => now)
  for (let i = 0; i < 6; i++) expect(budget.admit(false)).toBe(true)
  expect(budget.admit(false)).toBe(false)
  now = 59999
  expect(budget.admit(false)).toBe(false)
  now = 60000
  expect(budget.admit(false)).toBe(true)
})
test('images share total budget and have a separate limit', () => {
  const budget = new RequestBudget(() => 0)
  expect(budget.admit(true)).toBe(true)
  expect(budget.admit(true)).toBe(true)
  expect(budget.admit(true)).toBe(false)
  for (let i = 0; i < 4; i++) expect(budget.admit(false)).toBe(true)
  expect(budget.admit(false)).toBe(false)
})

test('owner can reduce limits and disable images', () => {
  const limits = readLimits({ VISIONCLAUDE_REQUESTS_PER_MINUTE: '2', VISIONCLAUDE_IMAGES_PER_MINUTE: '0' })
  const budget = new RequestBudget(() => 0, limits)
  expect(budget.admit(true)).toBe(false)
  expect(budget.admit(false)).toBe(true)
  expect(budget.admit(false)).toBe(true)
  expect(budget.admit(false)).toBe(false)
})
test('invalid or excessive configuration fails closed', () => {
  for (const value of ['0', '7', '-1', '1.5', '', 'NaN', ' 2']) {
    expect(() => readLimits({ VISIONCLAUDE_REQUESTS_PER_MINUTE: value })).toThrow()
  }
  expect(() => readLimits({ VISIONCLAUDE_REQUESTS_PER_MINUTE: '1', VISIONCLAUDE_IMAGES_PER_MINUTE: '2' })).toThrow()
  expect(readLimits({ VISIONCLAUDE_REQUESTS_PER_MINUTE: '1' })).toEqual({ requests: 1, images: 1 })
})
