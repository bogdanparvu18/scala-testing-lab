import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, writeFile, rm } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { exportDocument } from './export-ast.mjs';

const langiumRoot = process.env.LANGIUM_ROOT;
if (!langiumRoot) throw new Error('Set LANGIUM_ROOT to the built clinical-dsl-demo directory.');
const fixture = `// Supplementary character exercises UTF-16: 🧪
patient DemoPatient { age 30 condition DemoCondition }
medication paracetamol { 1 mg route PO frequency PRN }
plan DemoPlan { for DemoPatient prescribe paracetamol }
show DemoPlan
`;

async function project(text, release = 'test-release') {
  const directory = await mkdtemp(path.join(os.tmpdir(), 'clinical-bridge-'));
  const input = path.join(directory, 'fixture.clinical');
  try {
    await writeFile(input, text);
    return await exportDocument({ langiumRoot, input, release });
  } finally {
    await rm(directory, { recursive: true, force: true });
  }
}

test('projects linked AST nodes with exact source text and UTF-16 positions', async () => {
  const request = await project(fixture);
  assert.equal(request.schemaVersion, '1');
  assert.equal(request.policyVersion, 'exact-v1');
  assert.equal(request.terminologyRelease, 'test-release');
  assert.equal(request.document.text, fixture);
  assert.equal(request.mentions.length, 1);
  const m = request.mentions[0];
  assert.equal(m.originalText, 'paracetamol');
  assert.equal(m.role, 'medication');
  assert.equal(m.patientRef, 'DemoPatient');
  assert.equal(m.orderId, 'DemoPlan');
  assert.deepEqual(m.dose, { amount: 1, unit: 'mg' });
  assert.equal(m.source.start.offset, fixture.indexOf('medication'));
  assert.deepEqual(m.source.start, { line: 2, character: 0, offset: fixture.indexOf('medication') });
  assert.equal(fixture.slice(m.source.start.offset, m.source.end.offset), m.source.text);
  assert.equal(m.source.text, 'medication paracetamol { 1 mg route PO frequency PRN }');
  assert.equal('productStrength' in m, false);
  assert.equal('doseForm' in m, false);
});

test('exports only plans selected with show', async () => {
  const request = await project(`${fixture}\nplan Unselected { for DemoPatient prescribe paracetamol }\n`);
  assert.deepEqual(request.mentions.map(m => m.orderId), ['DemoPlan']);
});

test('rejects syntax and unresolved references', async () => {
  await assert.rejects(project(fixture.replace('route PO', 'route INVALID')), /errors|Expecting|expected|Lexing/);
  await assert.rejects(project(fixture.replace('prescribe paracetamol', 'prescribe MissingDrug')), /reference|resolve/);
});

test('accepts positive doses and rejects zero', async () => {
  assert.equal((await project(fixture.replace('1 mg', '15 mg'))).mentions[0].dose.amount, 15);
  await assert.rejects(project(fixture.replace('1 mg', '0 mg')), /greater than zero/);
});

test('rejects duplicate declarations before dereferencing', async () => {
  await assert.rejects(project(`${fixture}\nmedication paracetamol { 2.5 mg route PO frequency PRN }`), /Duplicate medication/);
  await assert.rejects(project(`${fixture}\npatient DemoPatient { age 35 condition Other }`), /Duplicate patient/);
  await assert.rejects(project(`${fixture}\nplan DemoPlan { for DemoPatient prescribe paracetamol }`), /Duplicate plan/);
});

test('rejects repeated or absent show statements', async () => {
  await assert.rejects(project(`${fixture}\nshow DemoPlan`), /more than once/);
  await assert.rejects(project(fixture.replace('show DemoPlan', '')), /No show statement/);
});

test('exports explicit product strength and dose form separately from the administered dose', async () => {
  const text = fixture.replace('1 mg route', '1 mg strength "500 mg" doseForm "Oral Tablet" route');
  const request = await project(text);
  assert.deepEqual(request.mentions[0].dose, { amount: 1, unit: 'mg' });
  assert.equal(request.mentions[0].productStrength, '500 mg');
  assert.equal(request.mentions[0].doseForm, 'Oral Tablet');
  assert.equal(text.slice(request.mentions[0].source.start.offset, request.mentions[0].source.end.offset), request.mentions[0].source.text);
});

test('accepts concentration and unit variations without applying demo dose options to strength', async () => {
  for (const strength of ['325 mg', '0.5 g', '160 mg/5 ml']) {
    const request = await project(fixture.replace('1 mg route', `1 mg strength "${strength}" doseForm "Oral Tablet" route`));
    assert.equal(request.mentions[0].productStrength, strength);
  }
});

test('validates the pair of product qualifiers and positive supported strength representation', async () => {
  await assert.rejects(project(fixture.replace('1 mg route', '1 mg strength "325 mg" route')), /together/);
  await assert.rejects(project(fixture.replace('1 mg route', '1 mg doseForm "Oral Tablet" route')), /together/);
  for (const strength of ['0 mg', '12 mg/0 ml', '500 percent', '-1 mg']) {
    await assert.rejects(project(fixture.replace('1 mg route', `1 mg strength "${strength}" doseForm "Oral Tablet" route`)), /strength|positive/);
  }
});

const colonFixture = `// UTF-16 🧪
Patient DemoPatient: age 30, condition DemoCondition
Medication paracetamol: 15 mg, strength 160 mg/5 ml, doseForm Oral Solution, route PO, frequency PRN
Plan DemoPlan: for DemoPatient, prescribe paracetamol
show DemoPlan
`;
test('keeps the entire approved frequency in both the mention and its original source', async () => {
  for (const [value, expected] of [['6H', 'Q6H'], ['4-6H PRN', 'Q4-6H PRN'], ['"q3h prn"', 'Q3H PRN']]) {
    const mention = (await project(colonFixture.replace('frequency PRN', 'frequency ' + value))).mentions[0];
    assert.equal(mention.frequency, expected);
    assert.ok(mention.source.text.includes('frequency ' + value));
  }
  await assert.rejects(project(colonFixture.replace('frequency PRN', 'frequency 6-4H PRN')), /Ranges must increase/);
});

test('colon syntax exports the same contract and exact source positions', async () => {
  const request = await project(colonFixture);
  const m = request.mentions[0];
  assert.deepEqual(m.dose, { amount: 15, unit: 'mg' });
  assert.equal(m.productStrength, '160 mg/5 ml');
  assert.equal(m.doseForm, 'Oral Solution');
  assert.equal(m.originalText, 'paracetamol');
  assert.equal(m.patientRef, 'DemoPatient');
  assert.equal(colonFixture.slice(m.source.start.offset, m.source.end.offset), m.source.text);
  assert.equal(m.source.text, colonFixture.split('\n')[2]);
  assert.equal(request.schemaVersion, '1');
});


const boundFixture = `// UTF-16 🧪
Patient DemoPatient: age 30, condition DemoCondition
Medication MyLocalAlias: rxcui "10", rxnormRelease "2026-10-05", dose 1mg, route PO, frequency PRN
Plan DemoPlan: prescribe mylocalalias, for DemoPatient
show DemoPlan
`;
test('rejects an edited bound dose that would silently round at a monograph boundary', async () => {
  const order = amount => boundFixture.replace('dose 1mg', `dose ${amount}mg`);
  await assert.rejects(project(order('1000.00000000000001'), '2026-10-05'), /dose would be rounded/i);
  for (const spelling of ['1000.0000', '0.00000001', '0.1']) {
    const { mentions: [mention] } = await project(order(spelling), '2026-10-05');
    assert.equal(mention.dose.amount, Number(spelling));
  }
});

test('exports explicit RxCUI identity and release without treating the local alias as a product name', async () => {
  const request = await project(boundFixture, '2026-10-05');
  assert.equal(request.schemaVersion, '2');
  assert.equal(request.policyVersion, 'explicit-product-v1');
  const m = request.mentions[0];
  assert.equal(m.originalText, 'MyLocalAlias');
  assert.deepEqual(m.productBinding, { rxcui: '10', release: '2026-10-05' });
  assert.deepEqual(m.dose, { amount: 1, unit: 'mg' });
  assert.equal(boundFixture.slice(m.source.start.offset, m.source.end.offset), m.source.text);
  assert.equal(m.source.text, boundFixture.split('\n')[2]);
  assert.equal('productStrength' in m, false);
  assert.equal('doseForm' in m, false);
  const reopened = await project(boundFixture, '2026-10-05');
  assert.deepEqual(reopened.mentions[0].productBinding, m.productBinding);
});

test('exports the exact visible product and RxCUI on the configured release, preserving the alias', async () => {
  const display = 'Synthetic Aspirin "Brand" 81 MG / Oral Tablet [Demo]';
  const text = boundFixture.replace('rxnormRelease "2026-10-05"', `product ${JSON.stringify(display)}`);
  const request = await project(text, '2026-11-02');
  assert.equal(request.schemaVersion, '2');
  const m = request.mentions[0];
  assert.equal(m.originalText, 'MyLocalAlias');
  assert.deepEqual(m.productBinding, { rxcui: '10', release: '2026-11-02', display });
  assert.equal(m.source.text, text.split('\n')[2]);
  assert.equal(request.terminologyRelease, '2026-11-02');
  await assert.rejects(project(text, '2026-02-30'), /invalid.*release/i);
  await assert.rejects(project(text.replace('rxcui "10", ', ''), '2026-11-02'), /RxCUI/i);
  await assert.rejects(project(text.replace(JSON.stringify(display), '"   "'), '2026-11-02'), /blank|empty/i);
});

test('bare search text cannot be exported until the editor inserts the selected product', async () => {
  const release = '2026-10-05';
  const binding = 'product "aspirin synthetic product" rxcui "900001"';
  const completed = boundFixture.replace('rxcui "10", rxnormRelease "2026-10-05"', binding);
  for (const draft of [
    completed.replace(binding, 'aspi'),
    completed.replace('Plan DemoPlan:', 'aspi\nPlan DemoPlan:')
  ]) {
    await assert.rejects(project(draft, release), /Lexing\/parsing failed/);
  }

  const { mentions: [mention] } = await project(completed, release);
  assert.deepEqual(mention.productBinding, { rxcui: '900001', display: 'aspirin synthetic product', release });
  assert.equal(mention.originalText, 'MyLocalAlias');
  assert.equal(mention.orderId, 'DemoPlan');
  assert.deepEqual(mention.dose, { amount: 1, unit: 'mg' });
  assert.equal(mention.route, 'PO');
  assert.equal(mention.frequency, 'PRN');
});

test('rejects binding/version mismatch before producing a terminology request', async () => {
  await assert.rejects(project(boundFixture, '2026-09-07'), /selected from RxNorm|release/i);
});

test('rejects partial, invalid and duplicate bindings', async () => {
  await assert.rejects(project(boundFixture.replace('rxcui "10", ', ''), '2026-10-05'), /together|RxCUI|binding/i);
  await assert.rejects(project(boundFixture.replace('rxnormRelease "2026-10-05", ', ''), '2026-10-05'), /product name|release|binding/i);
  await assert.rejects(project(boundFixture.replace('rxcui "10"', 'rxcui "0"'), '2026-10-05'), /RxCUI/i);
  await assert.rejects(project(boundFixture.replace('rxcui "10"', 'rxcui "10", rxcui "11"'), '2026-10-05'), /duplicate|once/i);
});

test('mixed bound and unbound medications use schema2 without inventing bindings', async () => {
  const text = boundFixture + `Medication paracetamol: dose 2mg route PO frequency PRN
Plan OtherPlan: prescribe paracetamol for DemoPatient
show OtherPlan
`;
  const request = await project(text, '2026-10-05');
  assert.equal(request.schemaVersion, '2');
  assert.equal(request.mentions.length, 2);
  assert.deepEqual(request.mentions[0].productBinding, { rxcui: '10', release: '2026-10-05' });
  assert.equal('productBinding' in request.mentions[1], false);
});

test('pins the confirmed DIN and PDF revision from the saved declaration across edits and repeated export', async () => {
  const hash = 'bf'.repeat(32);
  const pin = `// @monograph MyLocalAlias 10 2026-10-05 00000001 ${hash}`;
  const text = boundFixture.replace('Medication MyLocalAlias:', `${pin}\nMedication MyLocalAlias:`);
  const result = await project(text, '2026-10-05');
  assert.equal(result.schemaVersion, '3');
  assert.equal(result.policyVersion, 'explicit-monograph-v1');
  const edited = await project(text.replace('1mg', '2mg').replace('frequency PRN', 'frequency 6H PRN'), '2026-10-05');
  assert.deepEqual(edited.mentions[0].monographSource, { din: '00000001', sha256: hash });
  assert.deepEqual(result.mentions[0].monographSource, edited.mentions[0].monographSource);
  assert.deepEqual(edited.mentions[0].dose, { amount: 2, unit: 'mg' });
  assert.equal(edited.mentions[0].frequency, 'Q6H PRN');
  await assert.rejects(project(text.replace('MyLocalAlias 10 2026-', 'MyLocalAlias 11 2026-'), '2026-10-05'), /monograph|RxCUI/i);
});

test('exports a compact default, its editable fields and its exact Canadian monograph', async () => {
  const release = '2026-10-05';
  const hash = 'bf'.repeat(32);
  const display = 'Example 500 MG Oral Tablet';
  const product = `// @rxnorm Morning 900001 ${release} 00000001 "${display}"`;
  const monograph = `// @monograph Morning 900001 ${release} 00000001 ${hash}`;
  const declaration = 'Medication Morning: dose 500 mg route PO frequency 4-6H PRN strength 500 mg';
  const text = [
    'Patient DemoPatient: age 30, condition DemoCondition', product, monograph, declaration,
    'Plan DemoPlan: prescribe Morning for DemoPatient', 'show DemoPlan', ''
  ].join('\n');
  const { schemaVersion, mentions: [mention] } = await project(text, release);
  assert.equal(schemaVersion, '3');
  assert.deepEqual(mention.productBinding, { rxcui: '900001', release, display });
  assert.deepEqual(mention.monographSource, { din: '00000001', sha256: hash });
  assert.deepEqual(mention.dose, { amount: 500, unit: 'mg' });
  assert.equal(mention.route, 'PO');
  assert.equal(mention.frequency, 'Q4-6H PRN');
  assert.equal(mention.productStrength, '500 mg');
  assert.equal('doseForm' in mention, false);
  assert.equal(mention.source.text, declaration);
  assert.equal(text.slice(mention.source.start.offset, mention.source.end.offset), declaration);
  const differentDIN = monograph.replace('00000001', '00000002');
  await assert.rejects(project(text.replace(monograph, differentDIN), release), /monograph|DIN/i);
});

test('preserves each ingredient-named order, its updated Plan and its own product and monograph', async () => {
  const release = '2026-10-05';
  const products = [
    { name: 'acetaminophen', rxcui: '209459', display: 'acetaminophen 500 MG Oral Tablet [Tylenol]',
      din: '00559407', hash: 'b871304165f3b47e6ac51df47044be2cfe8a68c6d968ff32010a759bb1dc72aa', plan: 'FirstPlan' },
    { name: 'aspirin', rxcui: '198471', display: 'aspirin 500 MG Oral Tablet',
      din: '02150336', hash: '005f3995192a65f39e9983a0d866427bd57416f3282c70227d5a29ec53318214', plan: 'SecondPlan' }
  ];
  const lines = ['Patient DemoPatient: age 30, condition DemoCondition'];
  for (const { name, rxcui, display, din, hash, plan } of products) {
    lines.push(`// @rxnorm ${name} ${rxcui} ${release} ${din} "${display}"`,
      `// @monograph ${name} ${rxcui} ${release} ${din} ${hash}`,
      `Medication ${name}: dose 500 mg route PO frequency 4-6H PRN strength 500 mg`,
      `Plan ${plan}: prescribe ${name} for DemoPatient`, `show ${plan}`);
  }
  const text = lines.join('\n');
  const { mentions } = await project(text, release);
  assert.equal(mentions.length, products.length);
  for (const { name, rxcui, display, din, hash, plan } of products) {
    const mention = mentions.find(item => item.orderId === plan);
    assert.equal(mention?.originalText, name);
    assert.deepEqual(mention.productBinding, { rxcui, release, display });
    assert.deepEqual(mention.monographSource, { din, sha256: hash });
  }
  await assert.rejects(project(text.replace('prescribe acetaminophen', 'prescribe Dimineata'), release),
    /reference|Dimineata/i);
});
