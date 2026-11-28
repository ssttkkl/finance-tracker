import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { cpSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { isDeepStrictEqual } from 'node:util';
import { cashListFixture, withTransfer } from './cash-list-cache-fixture.mjs';
import { measureCommand } from '../large-measure.mjs';

const [install, output] = process.argv.slice(2);
assert(install && output);
const { openStore } = await import(pathToFileURL(resolve(install, 'node_modules/finance-tracker-cli/lib/host.mjs')));
const binary = resolve(install, 'node_modules/.bin/ft');
const root = mkdtempSync(join(tmpdir(), 'segmented-cash-page-'));
const key = Buffer.alloc(32, 45).toString('base64');
const token = 'synthetic-segmented-cash-page';
const session = { user: { email: 'segmented-cash@example.invalid' }, active_workspace_id: 'workspace-a',
    workspaces: [{ id: 'workspace-a', name: 'Synthetic', role: 'editor' }] };
const workspace = session.active_workspace_id;
const report = { node: process.version, samples: [], checks: {}, gate: 'cli.cash-list argv; prototype opt-in' };
const checksum = (value) => createHash('sha256').update(value).digest('hex');
const parity = (actual, expected) => assert(isDeepStrictEqual(actual, expected), 'Exact cash page changed');
const env = Object.fromEntries(Object.entries(process.env).filter(([name]) =>
    name !== 'NODE_OPTIONS' && !name.startsWith('FT_DIAGNOSTIC_')));
const list = (start) => ['cash', 'list', '--start-index', String(start), '--limit', '20', '--workspace', workspace];
const main = list(0);

const expanded = cashListFixture();
for (const name of ['cash_transactions', 'cash_transaction_components', 'cash_entries',
    'cash_entry_members', 'cash_source_bindings']) expanded.facts[name].length = 80;
const valid = withTransfer(expanded);
const facts = valid.facts;

const relatedOffsets = [3, 35, 70];
const group = relatedOffsets.map(index => facts.cash_transactions[index]);
const [charge, mirror, refund] = group;
const groupedEntry = facts.cash_entry_members.find(member => member.transaction_id === charge.id).entry_id;
const priorEntries = new Set();
for (const [index, row] of group.entries()) {
    const part = facts.cash_transaction_components.find(component => component.cash_transaction_id === row.id);
    const member = facts.cash_entry_members.find(member => member.transaction_id === row.id);
    const amount = index < 2 ? '-100' : '25';
    Object.assign(row, { amount, record_type: index < 2 ? 'consumption' : 'refund' });
    part.amount = amount;
    if (index !== 0) {
        priorEntries.add(member.entry_id);
        member.entry_id = groupedEntry;
    }
}
facts.cash_entries = facts.cash_entries.filter(entry => !priorEntries.has(entry.id));
charge.occurred_at = '2026-12-31T00:00:00Z';

function related(id, kind, secondary, role, amount) {
    const rootPart = facts.cash_transaction_components.find(item => item.cash_transaction_id === charge.id);
    const other = facts.cash_transaction_components.find(item => item.cash_transaction_id === secondary.id);
    return { id, kind, primary_transaction_id: charge.id, secondary_transaction_id: secondary.id,
        primary_component_id: rootPart.id, secondary_component_id: other.id, anchor_transaction_id: charge.id,
        anchor_component_id: rootPart.id, primary_role: 'expense', secondary_role: role, state: 'confirmed',
        active: true, row_revision: '1', decision_group_id: null, decision_source: 'system', evidence: {},
        applied_amount: amount, rule_id: 'synthetic', created_by: 'synthetic', created_at: charge.created_at,
        decided_by: 'synthetic', decided_at: charge.created_at, decision_reason: '' };
}
facts.transaction_relations.push(related('31', 'payment_mirror', mirror, 'expense', '0'));
facts.transaction_relations.push(related('32', 'refund_offset', refund, 'refund', '25'));
for (const [index, row] of facts.cash_transactions.entries()) {
    row.note = 'synthetic source separation ' + '文'.repeat(1800);
    if (index !== 3) row.occurred_at = '2026-0' + (1 + index % 6) + '-10T00:00:00Z';
}
const fund = facts.cash_transactions[77];
Object.assign(fund, { record_type: 'transfer_out', record_subtype: 'ordinary_transfer', occurred_at: '2026-01-01T00:00:00Z' });
facts.accounts.push({ ...facts.accounts[0], id: '30', name: 'Synthetic investments', type: 'security' });
const fundPart = facts.cash_transaction_components.find(item => item.cash_transaction_id === fund.id);
facts.cash_investment_funding_relations = [{
    id: '33', cash_transaction_component_id: fundPart.id, investment_event_id: '4',
    direction: 'cash_to_investment', status: 'accepted', rule_id: 'synthetic', evidence: {}, active_slot: 'active',
    created_by: 'synthetic', created_at: fund.created_at, decided_by: 'synthetic', decided_at: fund.created_at,
    decision_reason: '', investment_event: { account_id: '30', currency: 'USD', from_amount: null, to_amount: '2.340000000000000001' },
}];

let remote = valid;
let routeMode = 'online';
let requests = [];
const routes = ['/api/v1/auth/session', '/api/v1/ledger/version', '/api/v1/ledger/snapshot'];
const server = createServer((request, response) => {
    if (routeMode === 'offline') { request.socket.destroy(); return; }
    const { pathname } = new URL(request.url, 'http://127.0.0.1');
    requests.push(pathname);
    if (request.headers.authorization !== 'Bearer ' + token) return response.writeHead(401).end('{}');
    response.setHeader('Content-Type', 'application/json');
    if (pathname === routes[0]) response.end(JSON.stringify(routeMode === 'revoked'
        ? { ...session, active_workspace_id: null, workspaces: [] } : session));
    else if (pathname === routes[1]) response.end(JSON.stringify({ ledger_seq: remote.ledger_seq }));
    else if (pathname === routes[2]) response.end(routeMode === 'bad-response' ? '{' : JSON.stringify(remote));
    else response.writeHead(404).end('{}');
});

server.listen(0, '127.0.0.1');
await once(server, 'listening');
const origin = 'http://127.0.0.1:' + server.address().port;
function storeAt(directory, action) {
    process.env.FT_CLI_STORAGE_KEY = key;
    process.env.FT_CLI_STATE_DIR = directory;
    const store = openStore(origin, true);
    assert(!store.error);
    let commit = false;
    try {
        const value = action(store, store.workspaceSlot(token, session.user.email, workspace));
        commit = true;
        return value;
    } finally { store.close(commit); }
}
function seed(label) {
    const directory = join(root, label);
    storeAt(directory, store => store.write('session', JSON.stringify({ token, session })));
    return directory;
}
function inspect(directory, locateMembers = false) {
    return storeAt(directory, (store, slot) => {
        const manifest = store.readLedgerManifest(slot);
        const derived = store.slots(slot + '.diagnostic-cash-list.');
        if (!manifest) return { noSnapshot: true, derivedCount: derived.length };
        const text = store.readLedgerSnapshot(slot, manifest);
        const snapshot = JSON.parse(text).ledger.snapshot;
        assert.equal(snapshot.ledger_seq, manifest.ledgerSeq);
        const prefix = '"ledger":{"snapshot":';
        const from = text.indexOf(prefix);
        const to = text.lastIndexOf(',"synced_at":');
        assert(from >= 0 && to > from + prefix.length);
        const placements = locateMembers ? group.map(row => {
            const start = text.indexOf(JSON.stringify(row.record_id));
            assert(start >= 0);
            return Math.floor(Buffer.byteLength(text.slice(0, start)) / 131072);
        }) : undefined;
        return { seq: manifest.ledgerSeq, generation: manifest.generation, bytes: manifest.bytes, blocks: manifest.blocks,
            snapshotDigest: checksum(text.slice(from + prefix.length, to)), derivedCount: derived.length, placements };
    });
}
const identicalView = ({ synced_at, ...value }) => value;
async function run(directory, label, { args = main, indexed = false, trace = true, fault = false, error = false } = {}) {
    requests = [];
    const traceFile = join(root, label + '.trace.jsonl');
    const childEnv = { ...env, FT_CLI_SERVER: origin, FT_CLI_STATE_DIR: directory, FT_CLI_STORAGE_KEY: key };
    if (indexed) childEnv.FT_DIAGNOSTIC_CASH_LIST = 'strict';
    if (trace) childEnv.FT_DIAGNOSTIC_CASH_PHASES = traceFile;
    if (fault) childEnv.FT_DIAGNOSTIC_SEGMENTED_PAGE_FAILURE = '1';
    let result;
    let value;
    try {
        result = await measureCommand(binary, [...args, '--json'], {
            env: childEnv, timeoutMs: 20000, outputDir: root, label,
        });
        assert(!error, 'Invalid fixture unexpectedly produced a page');
        value = result.value;
    } catch (failure) {
        if (!error || !failure.measurement) throw new Error('Installed cash list failed in ' + label, { cause: failure });
        result = failure.measurement;
        value = JSON.parse(readFileSync(join(root, label + '.json'), 'utf8'));
        assert.equal(result.code, 1);
        assert(typeof value.error?.code === 'string');
    }
    const phases = trace ? (() => {
        try { return readFileSync(traceFile, 'utf8').trim().split('\n').filter(Boolean).map(JSON.parse); }
        catch (failure) { if (error && failure.code === 'ENOENT') return []; throw failure; }
    })() : [];
    const counts = (name) => phases.filter(item => item.phase === name);
    const sum = (name) => counts(name).reduce((bytes, item) => bytes + (item.count ?? 0), 0);
    const start = counts('diagnostic_list_build_start')[0];
    const finish = counts('diagnostic_list_build_ready')[0];
    const sample = { label, indexed, trace, requests: [...requests], ms: result.ms, rssBytes: result.rssBytes,
        ...(error ? { error: value.error.code } : { outputDigest: checksum(JSON.stringify(value)) }) };
    if (trace) Object.assign(sample, {
        hit: counts('diagnostic_list_hit').length === 1, authorityBytesVerified: sum('ledger_snapshot_verified'),
        authorityBytesDecrypted: sum('ledger_snapshot_decrypted'), authorityBytesWritten: sum('ledger_snapshot_written'),
        fullSnapshotDecodes: counts('ledger_cache_decoded').length, graphsBuilt: counts('ledger_graph_ready').length,
        directoryBytes: sum('diagnostic_read_directory'), columnBytes: sum('diagnostic_read_columns'),
        detailBytes: sum('diagnostic_read_details'), detailBlocks: counts('diagnostic_read_details').length,
        indexRejected: counts('diagnostic_list_derivation_rejected').length === 1,
        indexBuildMs: start && finish ? finish.timeMs - start.timeMs : null,
    });
    report.samples.push(sample);
    return { value, sample };
}

try {
    const base = seed('base');
    const derived = seed('derived');
    const a = await run(base, 'first-base');
    const b = await run(derived, 'first-segmented', { indexed: true });
    parity(identicalView(a.value), identicalView(b.value));
    assert.deepEqual(a.sample.requests, routes);
    assert.deepEqual(b.sample.requests, routes);
    assert(b.sample.authorityBytesWritten > 0 && b.sample.graphsBuilt === 1 && b.sample.indexBuildMs > 0 && !b.sample.hit);
    const first = inspect(derived, true);
    assert.equal(new Set(first.placements).size, 3, 'Confirmed relations should cross three original authenticated blocks');
    assert(first.derivedCount > 0);
    report.fixture = { transactions: 80, rawBlocks: first.blocks, relatedSourceBlocks: first.placements };
    const combined = b.value.page.items.find(item => item.entry_id === groupedEntry);
    assert.equal(combined?.amount, '-75');
    assert.equal(combined.member_count, 3);
    assert.deepEqual(combined.composition, ['payment_mirror', 'refund_offset']);

    const matchedBase = await run(derived, 'gate-argv-base', { trace: false });
    const matched = await run(derived, 'gate-argv-prototype', { indexed: true, trace: false });
    parity(matchedBase.value, matched.value);
    assert.equal(matchedBase.sample.outputDigest, matched.sample.outputDigest);
    const witness = await run(derived, 'gate-argv-witness', { indexed: true });
    parity(matchedBase.value, witness.value);
    assert(witness.sample.hit && witness.sample.authorityBytesVerified > first.bytes && witness.sample.columnBytes > 0 &&
        witness.sample.fullSnapshotDecodes === 0 && witness.sample.authorityBytesDecrypted === 0 && witness.sample.graphsBuilt === 0);
    assert(witness.sample.directoryBytes + witness.sample.columnBytes + witness.sample.detailBytes < first.bytes);
    const rawWitness = await run(derived, 'gate-argv-base-witness');
    assert(rawWitness.sample.authorityBytesDecrypted === first.bytes && rawWitness.sample.graphsBuilt === 1);
    assert.deepEqual(witness.sample.requests, routes.slice(0, 2));

    const currency = [...main, '--currency', 'CNY'];
    const cny = await run(derived, 'currency-segmented', { args: currency, indexed: true });
    parity((await run(derived, 'currency-shared', { args: currency })).value, cny.value);
    assert(cny.sample.hit && cny.value.page.monthly_summaries.length > 0);
    const follow = [...list(20), '--currency', 'CNY', '--ledger-seq', valid.ledger_seq];
    const second = await run(derived, 'pinned-index-page', { args: follow, indexed: true });
    parity((await run(derived, 'pinned-shared-page', { args: follow })).value, second.value);
    assert(second.sample.hit && second.sample.detailBlocks === 2);
    assert.equal(second.value.page.start_index, 20);
    assert.equal(second.value.page.total_count, cny.value.page.total_count);
    assert.deepEqual(second.value.page.monthly_summaries, []);
    assert(second.value.page.items.every(item => !cny.value.page.items.some(row => row.entry_id === item.entry_id)));

    const transferFilter = [...currency, '--hide-zero-amount', 'false', '--type', 'internal_transfer'];
    const transfer = await run(derived, 'transfer-segmented', { args: transferFilter, indexed: true });
    parity((await run(derived, 'transfer-shared', { args: transferFilter })).value, transfer.value);
    assert(transfer.sample.hit);
    assert(transfer.value.page.items.some(item => item.composition.includes('transfer_pair') && item.transfer));
    assert(transfer.value.page.items.some(item => item.business_label === 'bank_security_transfer' && item.transfer));
    report.checks.sharedPageExact = true;

    // The optional projection error follows a real block INSERT and cannot roll back the valid source.
    const failedIndex = seed('failed-index');
    const optional = await run(failedIndex, 'optional-index-domain-failure', { indexed: true, fault: true });
    assert(optional.sample.authorityBytesWritten > 0 && optional.sample.indexRejected);
    parity(identicalView(a.value), identicalView(optional.value));
    const afterFailure = inspect(failedIndex);
    assert.equal(afterFailure.seq, valid.ledger_seq);
    assert.equal(afterFailure.snapshotDigest, first.snapshotDigest);
    assert.equal(afterFailure.derivedCount, 0);
    report.checks.indexFailureKeptAuthority = true;

    remote = structuredClone(valid);
    remote.ledger_seq = String(BigInt(valid.ledger_seq) + 1n);
    remote.facts.cash_entries.find(entry => entry.id === groupedEntry).note = 'Synthetic new version';
    routeMode = 'bad-response';
    const failedRemote = await run(derived, 'failed-version-fetch', { indexed: true, error: true });
    assert.equal(failedRemote.value.error.code, 'protocol_error');
    parity(inspect(derived, true), first);
    routeMode = 'offline';
    const offline = await run(derived, 'old-version-offline', { indexed: true });
    assert(offline.sample.hit && offline.sample.requests.length === 0);
    parity({ ...b.value, offline: true }, offline.value);
    routeMode = 'online';
    const newer = await run(derived, 'changed-version', { indexed: true });
    const newerBase = await run(base, 'changed-version-base');
    parity(identicalView(newerBase.value), identicalView(newer.value));
    assert(!newer.sample.hit && newer.sample.indexBuildMs > 0 && newer.value.ledger_seq === remote.ledger_seq);
    const stale = await run(derived, 'old-pin-rejected', { args: follow, indexed: true, error: true });
    assert.equal(stale.value.error.code, 'read_snapshot_changed');
    routeMode = 'offline';
    const newOffline = await run(derived, 'new-version-offline', { indexed: true });
    parity({ ...newer.value, offline: true }, newOffline.value);
    assert(newOffline.sample.hit && newOffline.sample.requests.length === 0);
    report.checks.generationAndOffline = true;

    // A malformed financial amount outside the first page still fails the existing whole-ledger options validation.
    routeMode = 'online';
    remote = structuredClone(remote);
    remote.ledger_seq = String(BigInt(remote.ledger_seq) + 1n);
    remote.facts.cash_investment_funding_relations[0].investment_event.to_amount = 'invalid-amount';
    const category = await run(derived, 'publish-typed-source-with-invalid-cash-options', {
        args: ['category', 'list', '--workspace', workspace],
    });
    assert(category.sample.authorityBytesWritten > 0);
    const beforeBadRead = inspect(derived);
    assert.equal(beforeBadRead.seq, remote.ledger_seq);
    assert(beforeBadRead.generation !== first.generation);
    const corruptBase = await run(derived, 'page-external-funding-base', { error: true });
    const corruptIndexed = await run(derived, 'page-external-funding-segmented', { indexed: true, error: true });
    parity(corruptBase.value, corruptIndexed.value);
    assert(!corruptIndexed.sample.hit && corruptIndexed.sample.indexBuildMs === null);
    parity(inspect(derived), beforeBadRead);
    report.checks.offPageCashFailureDoesNotInvalidateSource = true;

    routeMode = 'revoked';
    const revoked = await run(derived, 'access-revoked', { indexed: true, error: true });
    assert.equal(revoked.value.error.code, 'workspace_forbidden');
    const cleared = inspect(derived);
    assert(cleared.noSnapshot && cleared.derivedCount === 0);
    routeMode = 'offline';
    const denied = await run(derived, 'offline-after-revocation', {
        args: main.slice(0, 6), indexed: true, error: true,
    });
    assert.equal(denied.value.error.code, 'offline_sync_required');
    report.checks.revocationErasedBoth = true;
} finally {
    try { writeFileSync(output, JSON.stringify(report, null, 2) + '\n'); }
    finally {
        await new Promise(done => server.close(done));
        rmSync(root, { recursive: true, force: true });
    }
}
