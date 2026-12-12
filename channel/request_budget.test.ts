import { test, expect } from 'bun:test'
import { RequestBudget } from './request_budget'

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
