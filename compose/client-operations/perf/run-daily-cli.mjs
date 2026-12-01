import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { dailyBasicWriteIds } from './daily-cli-basic-writes.mjs';
import { dailyCategoryIds } from './daily-cli-category.mjs';
import { adjustedReviewId } from './daily-cli-choices.mjs';
import { dailyCommitIds } from './daily-cli-commit.mjs';
import { dailyImportAccountIds } from './daily-cli-import-accounts.mjs';
import { dailyMaintenanceIds } from './daily-cli-maintenance.mjs';
import { dailyMembershipIds } from './daily-cli-membership.mjs';
import { dailyRecoveryIds } from './daily-cli-recovery.mjs';
import { dailyConfirmationIds } from './daily-cli-confirmation.mjs';
import { dailyScenarios, scoreDailyCli } from './daily-cli-gate.mjs';
import { evaluate } from './gate.mjs';

const executors = [
    ['help', 'cli.help'],
    ...['version', 'auth.register', 'auth.login', 'auth.status', 'auth.logout', 'workspace.list', 'workspace.current', 'workspace.use', 'workspace.create', 'workspace.rename', 'workspace.delete', 'account.list', 'account.show', 'category.list',
        'cash.show', 'cash.record', 'cash.list.position', 'cash.list.first', 'cash.list.online', 'cash.list.offline', 'import.batches',
        'import.prepare.single', 'import.prepare.multi', 'import.review.single', 'import.review.multi',
        'import.file.add', 'import.file.replace', 'import.file.remove', 'import.map', 'import.cancel', ...dailyConfirmationIds, ...dailyBasicWriteIds, ...dailyCategoryIds, adjustedReviewId,
        ...dailyCommitIds, ...dailyImportAccountIds, ...dailyMaintenanceIds, ...dailyMembershipIds, ...dailyRecoveryIds]
        .map(id => [id, id]),
    ['cash.list', 'cli.cash-list'],
    ['cash.summary', 'cli.cash-summary'],
    ['import.items', 'cli.import-items'],
    ['import.item', 'cli.import-item'],
    ['import.processing', 'cli.import-processing'],
    ['cash.list.filtered', 'cash.list.filtered'],
    ['cash.list.cursor', 'cash.list.cursor'],
];
const installedReads = new Map(executors);
assert.equal(installedReads.size, executors.length, 'duplicate installed CLI executor');
const catalog = dailyScenarios();
const lanes = ['tools-session', 'workspace', 'directories', 'cash-reads', 'cash-writes', 'categories',
    'import-local', 'import-confirmation', 'import-accounts'];
function scenarioLane(id) {
    if (id === 'help' || id === 'version' || id.startsWith('auth.')) return 'tools-session';
    if (id.startsWith('workspace.')) return 'workspace';
    if (id === 'account.list' || id === 'account.show' || id === 'category.list') return 'directories';
    if (dailyCategoryIds.includes(id)) return 'categories';
    if (dailyImportAccountIds.includes(id)) return 'import-accounts';
    if (dailyConfirmationIds.includes(id) || dailyCommitIds.includes(id)) return 'import-confirmation';
    if (id.startsWith('import.')) return 'import-local';
    if (dailyBasicWriteIds.includes(id) || dailyMaintenanceIds.includes(id) || id === 'cash.resume' || id === 'cash.pending')
        return 'cash-writes';
    if (id.startsWith('cash.')) return 'cash-reads';
    throw new Error('missing installed CLI lane for ' + id);
}
const [mode, ...requested] = process.argv.slice(2);
const resetLanes = new Set(['cash-writes', 'categories', 'import-confirmation', 'import-accounts']);
const allIds = catalog.map(scenario => scenario.id);
function validateIds(ids) {
    assert.ok(Array.isArray(ids) && ids.length > 0, 'expected a nonempty list of scenario IDs');
    assert.equal(new Set(ids).size, ids.length, 'duplicate installed CLI scenario');
    for (const id of ids) assert.ok(allIds.includes(id) && installedReads.has(id), 'unknown installed CLI scenario: ' + id);
}
if (mode === '--plan' && requested.length <= 1) {
    const ids = requested.length ? JSON.parse(readFileSync(requested[0], 'utf8')) : allIds;
    validateIds(ids);
    const include = lanes.flatMap(lane => {
        const selected = ids.filter(id => scenarioLane(id) === lane);
        const size = resetLanes.has(lane) ? 2 : Math.max(1, selected.length);
        const parts = [];
        for (let start = 0; start < selected.length; start += size) {
            parts.push({ lane, part: parts.length + 1, cases: JSON.stringify(selected.slice(start, start + size)) });
        }
        return parts;
    });
    assert.deepEqual(include.flatMap(part => JSON.parse(part.cases)).sort(), [...ids].sort());
    console.log(JSON.stringify({ include }));
    process.exit(0);
}
if (mode === '--list-lanes' && requested.length === 0) {
    const used = new Set(catalog.map(scenario => scenarioLane(scenario.id)));
    assert.deepEqual([...used].sort(), [...lanes].sort());
    console.log(JSON.stringify(lanes));
    process.exit(0);
}
assert.ok((mode === undefined || mode === '--validate') && requested.length === 0 ||
    (mode === '--diagnostic' && requested.length > 0) ||
    (mode === '--lane' && requested.length === 1 && lanes.includes(requested[0])) ||
    (mode === '--shard' && requested.length === 2 && lanes.includes(requested[0])),
    'usage: node run-daily-cli.mjs [--validate | --list-lanes | --plan [FILE] | --shard NAME IDS | --lane NAME | --diagnostic scenario-id ...]');
const diagnostic = mode === '--diagnostic';
const shardIds = mode === '--shard' ? JSON.parse(requested[1]) : undefined;
if (mode === '--shard') {
    validateIds(shardIds);
    assert.ok(shardIds.every(id => scenarioLane(id) === requested[0]), 'scenario outside its logical lane');
    assert.ok(!resetLanes.has(requested[0]) || shardIds.length <= 2, 'too many reset scenarios in a shard');
}
const required = mode === '--lane' ? catalog.filter(scenario => scenarioLane(scenario.id) === requested[0]) : catalog;
const ids = diagnostic ? requested : shardIds ?? required.map(scenario => scenario.id);
if (!diagnostic) {
    const catalogIds = new Set(catalog.map(scenario => scenario.id));
    const unknown = [...installedReads.keys()].filter(id => !catalogIds.has(id));
    assert.equal(unknown.length, 0, 'unexpected installed CLI executors: ' + unknown.join(', '));
    const missing = ids.filter(id => !installedReads.has(id));
    assert.equal(missing.length, 0, 'missing installed CLI executors: ' + missing.join(', '));
    dailyScenarios({ requireBudgets: true });
}
if (mode === '--validate') process.exit(0);
assert.equal(new Set(ids).size, ids.length, 'duplicate installed CLI scenario');
for (const id of ids) assert.ok(installedReads.has(id), 'missing installed CLI executor: ' + id);
if (ids.some(id => id !== 'help' && id !== 'version')) assert.ok(process.env.FT_TEST_POSTGRES_URL, 'a dedicated PostgreSQL test database is required');

const work = mkdtempSync(join(tmpdir(), 'ft-daily-cli-'));
try {
    const artifact = process.env.FT_PERF_DAILY_EVENTS;
    const eventsFile = artifact ? artifact + '.raw' : join(work, 'events.jsonl');
    if (artifact) writeFileSync(eventsFile, '', { flag: 'wx' });
    const env = { ...process.env, FT_PERF_EVENTS: eventsFile, FT_PERF_WARMUPS: '5', FT_PERF_SAMPLES: '30',
        FT_PERF_ONLY: ids.map(id => installedReads.get(id)).join(',') };
    for (const key of ['FT_PERF_REVIEW_EVIDENCE', 'FT_PERF_DAILY_AMBIGUITY']) delete env[key];
    if (ids.some(id => id.endsWith('.multi') || id.startsWith('import.file.'))) assert.ok(env.FT_PERF_DAILY_IMPORT_FIXTURE,
        'FT_PERF_DAILY_IMPORT_FIXTURE must identify the generated cross-source inputs');
    else delete env.FT_PERF_DAILY_IMPORT_FIXTURE;
    if (ids.includes(adjustedReviewId)) assert.ok(env.FT_PERF_DAILY_AMBIGUOUS_FIXTURE,
        'FT_PERF_DAILY_AMBIGUOUS_FIXTURE must identify the generated ambiguity inputs');
    else delete env.FT_PERF_DAILY_AMBIGUOUS_FIXTURE;
    const child = spawnSync(process.execPath, [fileURLToPath(new URL('./cli-bench.mjs', import.meta.url))],
        { env, stdio: ['ignore', 2, 2] });
    if (child.error) throw child.error;
    const scenarioByLegacyId = new Map([...installedReads].map(([id, legacy]) => [legacy, id]));
    let raw;
    try {
        raw = readFileSync(eventsFile, 'utf8');
    } catch (error) {
        if (error.code !== 'ENOENT') throw error;
        raw = '';
    }
    const events = raw.split('\n').filter(Boolean).map(line => {
        const event = JSON.parse(line);
        return { ...event, id: scenarioByLegacyId.get(event.id) };
    });
    if (artifact) {
        writeFileSync(artifact, events.map(event => JSON.stringify(event)).join('\n') + '\n', { flag: 'wx' });
    }
    const commandOk = child.status === 0;
    const result = diagnostic ? evaluate(catalog.filter(scenario => ids.includes(scenario.id)), events, commandOk)
        : mode === '--lane' || mode === '--shard'
            ? evaluate(catalog.filter(scenario => ids.includes(scenario.id)), events, commandOk)
            : scoreDailyCli(ids, events, commandOk);
    console.log(JSON.stringify({ diagnostic, ...result }, null, 2));
    if (!result.ok) process.exitCode = 1;
} finally {
    rmSync(work, { recursive: true, force: true });
}
