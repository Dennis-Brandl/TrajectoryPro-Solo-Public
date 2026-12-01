// Golden generator for :formkit-core. Bundled by tools/gen-formkit-goldens.sh with the reference
// esbuild and run with node. It imports the REFERENCE FormKit code (read-only) so the Kotlin port is
// tested against what the reference produces. Only form-schema files that need no npm deps may be
// imported here (never validate.ts, which pulls in ajv).
//
// Output (all under formkit-core/src/testFixtures/resources/formkit/):
//   corpus/kitchen-sink.json, corpus/samples/<package>__<stepOid>.json, corpus/edge/*.json
//   goldens/<name>.json   one array of {case, input, output} per golden section
//   (outside that folder) app/src/debug/assets/kitchen-sink.json  the debug preview's copy of the kitchen sink
//   index.txt             every .json file above, one relative path per line, byte-order sorted
import * as fs from 'node:fs'
import * as path from 'node:path'
import { withStepButtons } from 'C:/TrajectoryPro/MissionFormKit/packages/form-schema/src/step-buttons'
import { stripButtonBlocks } from 'C:/TrajectoryPro/MissionFormKit/packages/form-schema/src/step-bar'
import { signedLabel } from 'C:/TrajectoryPro/MissionFormKit/packages/form-schema/src/esignature'
import { computeValidation } from 'C:/TrajectoryPro/MissionFormKit/packages/form-schema/src/validation'
import { resolveSectionRows } from 'C:/TrajectoryPro/MissionFormKit/packages/form-schema/src/layout-rows'
import { parseColor, contrastRatio, guardAuthoredColor } from 'C:/TrajectoryPro/MissionFormKit/packages/form-renderer/src/color-guard'
import { kitchenSinkDocument } from 'C:/TrajectoryPro/MissionFormKit/packages/form-schema/src/fixtures/kitchen-sink'

const root = process.argv[2]
if (!root) throw new Error('usage: node entry.mjs <repo root>')
const out = path.join(root, 'formkit-core/src/testFixtures/resources/formkit')

export interface GoldenCase {
  case: string
  input: unknown
  output: unknown
}

function writeJson(rel: string, value: unknown): void {
  const file = path.join(out, rel)
  fs.mkdirSync(path.dirname(file), { recursive: true })
  fs.writeFileSync(file, JSON.stringify(value) + '\n')
}

/** Writes one golden section: goldens/<name>.json. Later tasks call this from their sections. */
export function writeGolden(name: string, cases: GoldenCase[]): void {
  writeJson(`goldens/${name}.json`, cases)
}

/** All documents of the corpus, as [path relative to formkit/, document]. */
const corpus: Array<[string, unknown]> = []

function addCorpus(rel: string, doc: unknown): void {
  corpus.push([rel, doc])
  writeJson(rel, doc)
}

// --- start clean so a removed sample cannot leave a stale file behind ---
fs.rmSync(path.join(out, 'corpus'), { recursive: true, force: true })
fs.rmSync(path.join(out, 'goldens'), { recursive: true, force: true })

// --- corpus: kitchen sink ---
addCorpus('corpus/kitchen-sink.json', kitchenSinkDocument)

// --- the debug form preview (app/src/debug) shows the same kitchen sink ---
{
  const file = path.join(root, 'app/src/debug/assets/kitchen-sink.json')
  fs.mkdirSync(path.dirname(file), { recursive: true })
  fs.writeFileSync(file, JSON.stringify(kitchenSinkDocument) + '\n')
}

// --- corpus: every form_document of the sample workflows (JSON_SCHEMA.md section 2) ---
const samplesDir = path.join(root, 'engine/src/testFixtures/resources/samples')
const used = new Set<string>()
function walkSpec(pkg: string, spec: any): void {
  const steps: any[] = Array.isArray(spec?.steps) ? spec.steps : []
  steps.forEach((step, i) => {
    if (step && step.form_document && typeof step.form_document === 'object') {
      const oid = String(step.oid ?? `step${i}`)
      let rel = `corpus/samples/${pkg}__${oid}.json`
      // Same package + step oid twice (e.g. a child copy): suffix -2, -3, ... in walk order.
      for (let n = 2; used.has(rel); n++) rel = `corpus/samples/${pkg}__${oid}-${n}.json`
      used.add(rel)
      addCorpus(rel, step.form_document)
    }
  })
  const children: any[] = Array.isArray(spec?.children) ? spec.children : []
  for (const child of children) walkSpec(pkg, child)
}
for (const f of fs.readdirSync(samplesDir).filter((n) => n.endsWith('.WFmaster')).sort()) {
  const pkg = f.slice(0, -'.WFmaster'.length)
  walkSpec(pkg, JSON.parse(fs.readFileSync(path.join(samplesDir, f), 'utf8')))
}

// --- corpus: hand-made edge documents ---
const casesDir = path.join(root, 'tools/formkit-cases')
for (const f of fs.readdirSync(casesDir).filter((n) => /^edge-.*\.json$/.test(n)).sort()) {
  addCorpus(`corpus/edge/${f}`, JSON.parse(fs.readFileSync(path.join(casesDir, f), 'utf8')))
}

// --- golden: rowsat (resolveSectionRows) for every corpus section at tablet and phone ---
{
  const cases: GoldenCase[] = []
  for (const [rel, doc] of corpus) {
    const sections: any[] = Array.isArray((doc as any)?.sections) ? (doc as any).sections : []
    sections.forEach((section, i) => {
      for (const bp of ['tablet', 'phone'] as const) {
        cases.push({
          case: `${rel}#${i}:${section.id}@${bp}`,
          input: { section, bp },
          output: resolveSectionRows(section, bp),
        })
      }
    })
  }
  writeGolden('rowsat', cases)
}

// --- golden: with-step-buttons (every corpus document plus null, as continue and as yesno) ---
{
  const cases: GoldenCase[] = []
  const docs: Array<[string, unknown]> = [['null', null], ...corpus]
  for (const [rel, doc] of docs) {
    for (const kind of ['continue', 'yesno'] as const) {
      cases.push({ case: `${rel}@${kind}`, input: { doc, kind }, output: withStepButtons(doc as any, kind) })
    }
  }
  writeGolden('with-step-buttons', cases)
}

// --- golden: strip-buttons (every corpus document) ---
writeGolden(
  'strip-buttons',
  corpus.map(([rel, doc]) => ({ case: rel, input: doc, output: stripButtonBlocks(doc as any) })),
)

// --- golden: signed-label ---
writeGolden(
  'signed-label',
  ['', '  ', 'Approve', 'Sign', 'sign off', 'Signature check', 'Sign and Save', ' Sign', 'Signed'].map((label) => ({
    case: JSON.stringify(label),
    input: label,
    output: signedLabel(label),
  })),
)

// --- golden: gate (computeValidation) for the hand-made cases in tools/formkit-cases/gate-cases.json ---
{
  const gateCases: any[] = JSON.parse(fs.readFileSync(path.join(casesDir, 'gate-cases.json'), 'utf8'))
  writeGolden(
    'gate',
    gateCases.map((c) => ({
      case: c.name,
      input: { doc: c.doc, values: c.values, settled: c.settled, signature: c.signature ?? null },
      output: computeValidation(c.doc, c.values, new Set<string>(c.settled), c.signature),
    })),
  )
}

// --- golden: colour-guard (guardAuthoredColor without a resolver, parseColor, contrastRatio to 4 decimals) ---
{
  const colourCases: any[] = JSON.parse(fs.readFileSync(path.join(casesDir, 'colour-cases.json'), 'utf8'))
  writeGolden(
    'colour-guard',
    colourCases.map((c) => {
      const fg = parseColor(c.color)
      const bg = parseColor(c.surface)
      return {
        case: c.name,
        input: { color: c.color, surface: c.surface },
        output: {
          guard: guardAuthoredColor(c.color, c.surface) ?? null,
          fg,
          bg,
          ratio: fg && bg ? Number(contrastRatio(fg, bg).toFixed(4)) : null,
        },
      }
    }),
  )
}

// --- golden sections are added by later tasks, above the index ---

// --- index.txt: every .json under formkit/, '/'-separated, byte-order sorted ---
function listJson(dir: string, prefix: string): string[] {
  const acc: string[] = []
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const rel = prefix + e.name
    if (e.isDirectory()) acc.push(...listJson(path.join(dir, e.name), rel + '/'))
    else if (e.name.endsWith('.json')) acc.push(rel)
  }
  return acc
}
const index = listJson(out, '').sort((a, b) => (a < b ? -1 : a > b ? 1 : 0))
fs.writeFileSync(path.join(out, 'index.txt'), index.join('\n') + '\n')
console.log(`formkit corpus: ${corpus.length} documents; index: ${index.length} files`)
