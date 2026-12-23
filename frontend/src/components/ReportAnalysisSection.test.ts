import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'

/** La mention d'avertissement doit être visible près du titre, avec « IA » dans une bulle d'aide. */
describe('mention IA', () => {
  const src = readFileSync(import.meta.dirname + '/ReportAnalysisSection.tsx', 'utf8')

  it('affiche l\'avertissement exigé', () => {
    expect(src).toContain('Résumé généré par <Term id="REPORT_ANALYSIS">IA</Term> : il peut contenir des erreurs, vérifiez la citation.')
  })

  it('l\'entrée du lexique existe', async () => {
    const { GLOSSARY } = await import('../glossary')
    expect(GLOSSARY.REPORT_ANALYSIS).toBeDefined()
  })
})
