import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { isSafeUrl } from '../format'

describe('lien du rapport semestriel', () => {
  it('n\'est un lien que pour une adresse https', () => {
    expect(isSafeUrl('https://www.example.org/rapport.pdf')).toBe(true)
    expect(isSafeUrl('http://www.example.org/rapport.pdf')).toBe(false)
    expect(isSafeUrl('javascript:alert(1)')).toBe(false)
    expect(isSafeUrl('')).toBe(false)
  })

  it('sans adresse sûre, le contenu reste affiché sans lien', () => {
    const src = readFileSync(import.meta.dirname + '/TtmSection.tsx', 'utf8')
    expect(src).toContain('<Term id="HALF_YEAR_REPORT">rapport semestriel</Term>')
  })
})
