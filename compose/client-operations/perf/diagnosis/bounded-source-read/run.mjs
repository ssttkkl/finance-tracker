import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const sections = [
    'accounts', 'account_aliases', 'statement_account_mappings', 'cash_categories', 'cash_transactions',
    'cash_transaction_components', 'cash_source_bindings', 'cash_source_empty_pages', 'transaction_relations',
    'cash_relation_candidates', 'cash_transaction_issues', 'cash_issue_candidates', 'cash_entries',
    'cash_entry_members', 'cash_investment_funding_relations',
];
const startTime = '2026-08-15T02:00:00Z';
const otherTime = '2026-08-14T02:00:00Z';
const documentKey = 'd'.repeat(64);
const digest = (...parts) => createHash('sha256').update(JSON.stringify(parts)).digest('hex');
const documentScope = digest('source-document-v1', 'icbc_credit', 'p', documentKey);
const pageProof = page => ({
    start: '2026-08-01T00:00:00Z', end: '2026-09-01T00:00:00Z',
    document_key: documentKey, page_total: 2, page_fingerprints: { [page]: 'e'.repeat(64) },
});
const bankOccurrence = digest('ccb_debit', 'a'.repeat(64), 'p', 'csv', 1);
const bankScope = digest('ccb_debit', 'a'.repeat(64), 'p');
const provider = digest('4200001234567890123456789012');
const origin = 'import';
function tx(id, source, payload, overrides = {}) {
    return {
        id: String(id), account_id: '10', state: 'posted', record_origin: origin, manual_transfer_id: null,
        row_revision: '9007199254740993', cash_granularity: 'atomic', source_type: source,
        record_id: 'synthetic-' + id, source_payload: payload, relation_metadata: null,
        source_fingerprint: null, manual_overrides: [], occurred_at: startTime, amount: '-20.00',
        currency: 'CNY', counterparty: '合成', counterparty_account: '', counterparty_account_attrs: [],
        note: '', category_id: null, record_type: 'consumption', record_subtype: 'not_applicable',
        created_at: startTime, deleted_at: null, deleted_by: '', delete_reason: '', ...overrides,
    };
}
function binding(id, transactionId, source, kind, scope, identityKind, identity, coverage = null) {
    return {
        id: String(id), transaction_id: String(transactionId), source_type: source, source_scope_kind: kind,
        source_scope_key: scope, identity_kind: identityKind, identity_key: identity, identity_strength: 'strong',
        stable_evidence_key: null, strategy_version: 'p', coverage, revision: '1',
        created_at: startTime, updated_at: startTime,
    };
}
function component(id, transactionId, ordinal) {
    return {
        id: String(id), cash_transaction_id: String(transactionId), account_id: '10', amount: '-10.00',
        currency: 'CNY', ordinal: String(ordinal), label: '', source_key: '', metadata_json: { diagnostic: 'µ' },
        created_at: startTime,
    };
}
function fixture(root, size, control) {
    const dir = mkdtempSync(join(root, 'seed-'));
    const data = Object.fromEntries(sections.map(section => [section, []]));
    const body = index => ({ marker: String(index), raw: '合成-'.repeat(768), decimal: 0 });
    const goodTime = control === 'bad-time' ? 'invalid-outside-result' : otherTime;
    data.cash_transactions = [
        tx(10, 'ccb_debit', body(10)), tx(2, 'ccb_debit', body(2)),
        tx(25, 'ccb_debit', body(25), { deleted_at: startTime }),
        tx(23, 'icbc_credit', body(23), { record_origin: 'manual' }),
        tx(26, 'wechat', body(26), { occurred_at: otherTime }),
        tx(27, 'wechat', body(27)), tx(28, 'ccb_debit', body(28), { record_origin: 'manual' }),
        ...Array.from({ length: size }, (_, i) => tx(100 + i, 'ccb_debit', body(100 + i), { occurred_at: goodTime })),
    ];
    data.cash_source_bindings = [
        binding(10, 2, 'ccb_debit', 'file_local', bankScope, 'file_occurrence', bankOccurrence),
        binding(2, 2, 'ccb_debit', 'account', 'scope', 'file_occurrence', bankOccurrence,
            control === 'bad-coverage' ? { unknown: 1 } : null),
        binding(3, 26, 'wechat', 'account', 'wechat:default:v1', 'provider_id', provider),
        binding(30, 23, 'icbc_credit', 'file_local', documentScope, 'file_occurrence', 'document-observation', pageProof(1)),
        binding(29, 25, 'icbc_credit', 'file_local', documentScope, 'file_occurrence', 'deleted-observation', { unknown: 1 }),
        ...Array.from({ length: size }, (_, i) => binding(100 + i, i + 100, 'ccb_debit', 'file_local',
            'unmatched', 'file_occurrence', String(i), {
                filters: Object.fromEntries(Array.from({ length: 32 }, (_, col) => [String(col), '合成范围'.repeat(15)])),
            })),
    ];
    if (control === 'ambiguous') {
        data.cash_source_bindings.push(binding(4, 2, 'ccb_debit', 'account', 'second-scope', 'file_occurrence', bankOccurrence));
    }
    if (control === 'bad-binding-id') {
        data.cash_source_bindings.at(-1).id = 'invalid-outside-result';
    }
    data.cash_transaction_components = [component(10, 2, 10), component(2, 2, 2),
        ...Array.from({ length: size }, (_, i) => component(100 + i, 100 + i, 1))];
    data.cash_source_empty_pages = [
        { source_type: 'icbc_credit', parser_version: 'p', document_key: documentKey, page_number: 2, coverage: pageProof(2) },
        { source_type: 'icbc_credit', parser_version: 'unmatched', document_key: documentKey, page_number: 2, coverage: pageProof(2) },
    ];
    if (control === 'bad-elsewhere') data.cash_investment_funding_relations = [{ broken: true }];
    const pages = [];
    const rowsPerPage = 12;
    for (const [index, section] of sections.entries()) {
        const rows = data[section];
        for (let offset = 0; offset < Math.max(rows.length, 1); offset += rowsPerPage) {
            const items = rows.slice(offset, offset + rowsPerPage);
            const position = { section, offset };
            const next = offset + items.length < rows.length
                ? { section, offset: offset + items.length }
                : sections[index + 1] ? { section: sections[index + 1], offset: 0 } : null;
            const page = chunk => ({
                workspace_id: 'synthetic', ledger_seq: '27', rules_version: 'synthetic-v1',
                category_directory_revision: '5', chunk,
            });
            if (section === 'cash_transactions' && offset === 0) {
                const row = Buffer.from(JSON.stringify(items[0]).replace('"decimal":0', '"decimal":9.007199254740993e+23'));
                const midpoint = Math.floor(row.length / 2);
                const middle = { section, offset: 0, fragment_offset: midpoint };
                const following = { section, offset: 1 };
                for (const [from, to, piecePosition, pieceNext] of [[0, midpoint, position, middle], [midpoint, row.length, middle, following]]) {
                    pages.push(page({ position: piecePosition, total: rows.length, items: [], next: pieceNext,
                        fragment: { total_bytes: row.length, base64: row.subarray(from, to).toString('base64') } }));
                }
                pages.push(page({ position: following, total: rows.length, items: items.slice(1), next, fragment: null }));
            } else {
                pages.push(page({ position, total: rows.length, items, next, fragment: null }));
            }
        }
    }
    if (control === 'stale') pages.at(-1).ledger_seq = '28';
    if (control === 'foreign') pages.at(-1).workspace_id = 'other-synthetic';
    if (control === 'missing') pages.pop();
    for (const [index, page] of pages.entries()) writeFileSync(join(dir, index + '.json'), JSON.stringify(page));
    return { dir, pages: pages.length, sourceRows: data.cash_transactions.length + data.cash_source_bindings.length +
        data.cash_source_empty_pages.length + data.cash_transaction_components.length };
}
function run(root, seed, mode, control) {
    const state = mkdtempSync(join(root, 'state-'));
    const result = spawnSync(process.env.FT_SOURCE_READ_FT, [], {
        encoding: 'utf8', timeout: 45000, env: { ...process.env,
            FT_SOURCE_READ_MODE: mode, FT_SOURCE_READ_INPUT: seed.dir, FT_SOURCE_READ_CONTROL: control,
            FT_SOURCE_READ_PAGE_COUNT: String(seed.pages), FT_CLI_STATE_DIR: state,
            FT_CLI_STORAGE_KEY: Buffer.alloc(32, 7).toString('base64'),
        },
    });
    assert.equal(result.status, 0, 'installed diagnostic exited without summary, status=' + result.status + ', signal=' + result.signal);
    return JSON.parse(result.stdout);
}
const root = mkdtempSync(join(tmpdir(), 'ft-source-read-'));
const report = [];
try {
    for (const size of [64, 512]) {
        const seed = fixture(root, size, 'none');
        const pair = [];
        for (const mode of ['oracle', 'bounded', 'bounded', 'oracle']) {
            const value = run(root, seed, mode, 'none');
            report.push({ control: 'none', background: size, sourceRows: seed.sourceRows, ...value });
            assert.equal(value.leftovers, 0);
            assert.equal(value.error, null);
            assert.deepEqual(value.record_ids, ['2', '10', '26']);
            assert.equal(value.aliases, 3);
            assert.deepEqual(value.ordinals, ['2', '10']);
            assert.ok(value.document_pages.includes('2'));
            assert.equal(value.document_complete, true);
            assert.ok(value.reasons.includes('source_identity_ambiguous'), 'fixture must exercise ambiguity');
            if (mode === 'bounded') {
                assert.equal(value.indexed, seed.sourceRows);
                assert.ok(value.disk_bytes > value.written_bytes);
                assert.equal(value.ciphertext_written, value.disk_bytes);
                assert.ok(value.ciphertext_read >= value.ciphertext_written);
                assert.ok(value.max_block_rows <= 16);
                assert.equal(value.max_hydrated_rows, 5);
            }
            pair.push(value);
        }
        assert.equal(new Set(pair.map(value => value.input_bytes)).size, 1);
        assert.equal(new Set(pair.map(value => value.proof)).size, 1);
    }
    for (const control of ['bad-time', 'bad-coverage', 'ambiguous', 'bad-binding-id', 'bad-elsewhere',
        'stale', 'foreign', 'missing', 'tamper', 'cancel', 'cancel-match']) {
        const seed = fixture(root, 24, control);
        const modes = ['tamper', 'cancel', 'cancel-match'].includes(control) ? ['bounded'] : ['oracle', 'bounded'];
        const failures = [];
        for (const mode of modes) {
            const value = run(root, seed, mode, control);
            report.push({ control, background: 24, sourceRows: seed.sourceRows, ...value });
            assert.equal(value.leftovers, 0);
            assert.equal(value.proof, null);
            assert.notEqual(value.error, null);
            if (control.startsWith('cancel')) assert.equal(value.error, 'diagnostic_cancelled');
            if (control === 'tamper') assert.equal(value.error, 'authentication');
            failures.push(value.error);
        }
        assert.equal(new Set(failures).size, 1);
    }
} finally {
    writeFileSync(join(process.env.FT_SOURCE_READ_ARTIFACTS, 'results.json'), JSON.stringify(report, null, 2));
    rmSync(root, { recursive: true, force: true });
}
