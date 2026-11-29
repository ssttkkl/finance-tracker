import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { existsSync, readFileSync } from 'node:fs';
import { copyFile, mkdir } from 'node:fs/promises';
import { join } from 'node:path';

const hash = value => createHash('sha256').update(value).digest('hex');
const sectionTotals = {
    accounts: 1, account_aliases: 0, statement_account_mappings: 7, cash_categories: 0,
    cash_transactions: 12724, cash_transaction_components: 12724, cash_source_bindings: 38558,
    cash_source_empty_pages: 0, transaction_relations: 2995, cash_relation_candidates: 0,
    cash_transaction_issues: 0, cash_issue_candidates: 0, cash_entries: 9729, cash_entry_members: 12724,
    cash_investment_funding_relations: 0,
};

function cacheSummary({ state, openStore, origin, storageKey, workspace }, published) {
    const originalDir = process.env.FT_CLI_STATE_DIR;
    const originalKey = process.env.FT_CLI_STORAGE_KEY;
    process.env.FT_CLI_STATE_DIR = state;
    process.env.FT_CLI_STORAGE_KEY = storageKey;
    try {
        const store = openStore(origin, false);
        assert.ok(!store.error, 'Cold cash cache unavailable');
        try {
            const session = JSON.parse(store.read('session'));
            assert.equal(session.session.active_workspace_id ?? session.session.activeWorkspaceId, workspace);
            const slot = store.workspaceSlot(session.token, session.session.user.email, workspace);
            const manifest = store.readLedgerManifest(slot);
            if (!published) {
                assert.equal(manifest, null);
                assert.equal(store.read(slot), null);
                return;
            }
            assert.equal(manifest?.format, 2);
            assert.equal(manifest.ledgerSeq, '2');
            store.verifyLedgerSnapshot(slot, manifest);
            assert.deepEqual(manifest.sections.map(row => row.name), [...Object.keys(sectionTotals), 'binding_index']);
            const sections = manifest.sections.map(({name, bytes, blocks}) => {
                const text = store.readLedgerSection(slot, manifest, name);
                assert.equal(Buffer.byteLength(text), bytes);
                return {name, bytes, blocks, sha256: hash(text)};
            });
            return {seq: '2', epochHash: hash(manifest.epoch), sections};
        } finally { store.close(false); }
    } finally {
        if (originalDir === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = originalDir;
        if (originalKey === undefined) delete process.env.FT_CLI_STORAGE_KEY;
        else process.env.FT_CLI_STORAGE_KEY = originalKey;
    }
}

export async function duplicateColdCashState(seed, copied) {
    cacheSummary(seed, false);
    for (const suffix of ['-wal', '-journal']) {
        assert.equal(existsSync(join(seed.state, 'client.sqlite' + suffix)), false, 'Closed login cache required');
    }
    await mkdir(copied.state, {mode: 0o700});
    await copyFile(join(seed.state, 'client.sqlite'), join(copied.state, 'client.sqlite'));
    cacheSummary(copied, false);
}

function pageReport(report) {
    assert.ok(report && report.errors.length === 0);
    assert.equal(report.started, 19);
    assert.deepEqual(report.requests.map(row => row.route), ['session', 'version', ...Array(16).fill('snapshotPage'), 'version']);
    assert.ok(report.requests.every(row => row.status === 200 && Number.isFinite(row.serverMs) && Number.isFinite(row.clientMs)));
    const pages = report.requests.filter(row => row.route === 'snapshotPage');
    const offsets = {};
    const totals = {};
    for (const page of pages) {
        assert.match(page.responseSha256, /^[0-9a-f]{64}$/);
        assert.ok(page.bundled && page.pageChunks.length > 0, 'Original negotiated snapshot required');
        for (const chunk of page.pageChunks) {
            assert.equal(chunk.fragmentOffset, 0);
            assert.equal(chunk.fragmentBytes, 0);
            assert.equal(chunk.offset, offsets[chunk.section] ?? 0);
            offsets[chunk.section] = chunk.offset + chunk.rows;
            totals[chunk.section] = chunk.total;
        }
    }
    assert.deepEqual(totals, sectionTotals);
    assert.deepEqual(offsets, sectionTotals);
    return report.requests.map(({route, status, serverMs, clientMs, responseDecodedBytes, responseWireBytes, page, pageChunks, responseSha256}) =>
        ({route, status, serverMs, clientMs, responseDecodedBytes, responseWireBytes, page, pageChunks, responseSha256}));
}

export function summarizeColdCash({control, traced, offline, controlReport, tracedReport, phaseFile, seed, copied}) {
    const controlRequests = pageReport(controlReport);
    const tracedRequests = pageReport(tracedReport);
    const pageIdentity = requests => requests.filter(row => row.route === 'snapshotPage')
        .map(({page, pageChunks, responseSha256}) => ({page, pageChunks, responseSha256}));
    assert.deepEqual(pageIdentity(controlRequests), pageIdentity(tracedRequests));
    const terminalHash = result => hash(JSON.stringify(result.value.page));
    assert.equal(terminalHash(control), terminalHash(traced));
    assert.equal(terminalHash(control), terminalHash(offline));
    const authority = cacheSummary(seed, true);
    assert.deepEqual(authority, cacheSummary(copied, true));
    const phases = readFileSync(phaseFile, 'utf8').trim().split('\n').map(line => JSON.parse(line));
    assert.ok(phases.every(row => typeof row.phase === 'string' && Number.isFinite(row.timeMs) &&
        Number.isSafeInteger(row.vmRssBytes) && Number.isSafeInteger(row.vmHwmBytes)));
    assert.equal(phases.filter(row => row.phase === 'snapshot_direct_rows').length, 16);
    assert.equal(phases.filter(row => row.phase === 'cash_page_transport_body').length, 16);
    assert.equal(phases.filter(row => row.phase === 'cash_page_appended').length, 16);
    assert.equal(phases.filter(row => row.phase === 'cash_version_transport_body').length, 2);
    assert.equal(phases.filter(row => row.phase === 'snapshot_direct_fallback').length, 0);
    assert.equal(phases.filter(row => row.phase.startsWith('cash_section_ready:')).length, 16);
    assert.equal(phases.filter(row => row.phase === 'cash_sample_sqlite_put_ready').length, 1);
    for (const required of ['cash_final_version_checked', 'cash_binding_order_ready', 'cash_manifest_ready',
        'cash_format2_publish_ready', 'ledger_relation_graph_start', 'ledger_relation_closure', 'ledger_projections',
        'ledger_sort_ready', 'ledger_scan_accumulated', 'ledger_scan_ready', 'ledger_items_ready', 'cash_derived_write_ready',
        'cash_commit_ready', 'cash_store_closed', 'cash_stdout_written']) {
        assert.ok(phases.some(row => row.phase === required), 'Missing ' + required);
    }
    const measure = ({ms, rssBytes, process}) => ({ms, rssBytes, userCpuMs: process.userCpuMs, systemCpuMs: process.systemCpuMs});
    return {control: measure(control), traced: measure(traced), offline: measure(offline), controlRequests,
        tracedRequests, phases, authority, terminal: { rows: 20, summaryHash: terminalHash(control), amount: '-103.13', currency: 'CNY' }};
}
