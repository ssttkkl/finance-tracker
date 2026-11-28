import assert from 'node:assert/strict';
import { once } from 'node:events';
import { cpSync, existsSync, mkdtempSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { isDeepStrictEqual } from 'node:util';
import { cashListFixture, withTransfer } from './cash-list-cache-fixture.mjs';
import { cashListScaleFixture, scaleCounts } from './cash-list-scale-fixture.mjs';
import { measureCommand } from '../large-measure.mjs';

const [installDir, report, baselineDir] = process.argv.slice(2);
assert(installDir && report && process.env.FT_DIAGNOSTIC_SQLITE_EXTENSION);
const root = mkdtempSync(join(tmpdir(), 'private-ft-derived-cache-'));
const installed = await import(pathToFileURL(resolve(installDir, 'node_modules/finance-tracker-cli/lib/host.mjs')));
const ft = resolve(installDir, 'node_modules/.bin/ft');
const defaultPlan = process.env.FT_DIAGNOSTIC_DEFAULT_COMPARE;
const atScale = process.env.FT_DIAGNOSTIC_SCALE === '1' || defaultPlan === 'scale';
const columnsOnly = process.env.FT_DIAGNOSTIC_COLUMNS_ONLY === '1';
const scopedOnly = process.env.FT_DIAGNOSTIC_COLUMN_SCOPE_COMPARE === '1';
assert([atScale && !defaultPlan, columnsOnly, scopedOnly, defaultPlan].filter(Boolean).length <= 1,
    'Select one synthetic fixture diagnostic');
assert(!defaultPlan || (baselineDir && ['small', 'scale'].includes(defaultPlan)));
const old = atScale ? cashListScaleFixture() : cashListFixture();
const email = 'cash-phase@example.invalid';
const token = 'synthetic-offline-fixture';
const session = { user: { email }, active_workspace_id: old.workspace_id,
    workspaces: [{ id: old.workspace_id, name: 'Synthetic', role: 'editor' }] };
const key = Buffer.alloc(32, 138).toString('base64');
const reportData = { samples: [], checks: {} };
let network = 'offline';
let snapshot = old;
let snapshotText;
let version = old.ledger_seq;
let requests = [];
let onlineSession = session;
const api = createServer((request, response) => {
    if (network === 'offline') {
        request.socket.destroy();
        return;
    }
    if (request.headers.authorization !== 'Bearer ' + token) {
        response.writeHead(401).end();
        return;
    }
    const path = new URL(request.url, 'http://127.0.0.1').pathname;
    requests.push(path);
    response.setHeader('Content-Type', 'application/json');
    if (path === '/api/v1/auth/session') response.end(JSON.stringify(onlineSession));
    else if (path === '/api/v1/ledger/version') response.end(JSON.stringify({ ledger_seq: version }));
    else if (path === '/api/v1/ledger/snapshot') response.end(snapshotText ?? JSON.stringify(snapshot));
    else response.writeHead(404).end();
});

try {
    api.listen(0, '127.0.0.1');
    await once(api, 'listening');
    const origin = 'http://127.0.0.1:' + api.address().port;
    const offline = join(root, 'original');
    const env = { ...process.env, FT_CLI_SERVER: origin, FT_CLI_STORAGE_KEY: key };
    const dbFile = path => join(path, 'client.sqlite');
    function writeLedger(directory, value) {
        process.env.FT_CLI_STATE_DIR = directory;
        process.env.FT_CLI_STORAGE_KEY = key;
        const store = installed.openStore(origin, true);
        let committed = false;
        try {
            assert(!store.error);
            store.write('session', JSON.stringify({ token, session }));
            const slot = store.workspaceSlot(token, email, value.workspace_id);
            const stored = JSON.stringify({ generation: 'synthetic', ledger: {
                snapshot: value, synced_at: value.facts.cash_transactions[0].created_at,
            } });
            store.write(slot, stored);
            committed = true;
            return Buffer.byteLength(stored);
        } finally {
            store.close(committed);
        }
    }

    async function run(label, state, mode, options, expectedError, observe = true, extraEnv = {},
        { binary = ft, limit = 20, zone = 'UTC' } = {}) {
        requests = [];
        const trace = join(root, label + '-trace.jsonl');
        const args = ['cash', 'list', ...(zone ? ['--timezone', zone] : []), '--limit', String(limit), ...options, '--json'];
        const before = statSync(dbFile(state)).size;
        let value;
        let measured;
        try {
            measured = await measureCommand(binary, args, {
                env: { ...env, FT_CLI_STATE_DIR: state, ...(observe ? { FT_DIAGNOSTIC_CASH_PHASES: trace } : {}),
                    ...(mode ? { FT_DIAGNOSTIC_CASH_LIST: mode } : {}), ...extraEnv },
                timeoutMs: atScale ? 120_000 : 30_000, outputDir: root, label,
            });
            value = measured.value;
            assert(!expectedError, 'Expected an error from the synthetic corruption fixture');
        } catch (failure) {
            if (!expectedError || !failure.measurement) throw failure;
            const output = JSON.parse(readFileSync(join(root, label + '.json'), 'utf8'));
            assert.equal(output.error?.code, expectedError);
            measured = failure.measurement;
        }
        let phases = [];
        if (observe) {
            try { phases = readFileSync(trace, 'utf8').split('\n').filter(Boolean).map(line => JSON.parse(line)); }
            catch (failure) { if (!expectedError || failure.code !== 'ENOENT') throw failure; }
        }
        const sum = (...names) => observe ? phases.filter(sample => names.includes(sample.phase))
            .reduce((total, sample) => total + (sample.count ?? 0), 0) : null;
        const events = name => observe ? phases.filter(sample => sample.phase === name).length : null;
        const from = phases.find(sample => sample.phase === 'diagnostic_list_build_start');
        const to = phases.findLast(sample => sample.phase === 'diagnostic_list_build_ready');
        const stage = (begin, end) => {
            const first = phases.find(sample => sample.phase === begin);
            const last = phases.findLast(sample => sample.phase === end);
            return first && last ? last.timeMs - first.timeMs : null;
        };
        const entry = {
            label, observed: observe, mode: mode || 'base', ms: measured.ms, rssBytes: measured.rssBytes,
            sourceAuthMs: stage('diagnostic_source_auth_start', 'diagnostic_source_authenticated'),
            columnScanMs: stage('diagnostic_column_scan_start', 'diagnostic_column_scan_ready'),
            detailScanMs: stage('diagnostic_column_scan_ready', 'diagnostic_detail_scan_ready'),
            oldArchiveJsonMs: stage('cache_utf8', 'ledger_cache_decoded'),
            originalCiphertextBytes: sum('cache_blob_loaded', 'diagnostic_source_ciphertext_read'),
            fullOriginalDecodes: events('ledger_cache_decoded'),
            directoryBytes: sum('diagnostic_read_directory'),
            columnBytes: sum('diagnostic_read_columns'),
            detailBytes: sum('diagnostic_read_details'),
            detailBlocks: events('diagnostic_read_details'),
            ciphertextBytesWritten: sum('diagnostic_block_written'),
            sourceStreamReads: events('diagnostic_source_authenticated'),
            projectionBuildMs: from && to ? to.timeMs - from.timeMs : null,
            hit: observe ? events('diagnostic_list_hit') === 1 : null,
            defaultHit: observe ? events('diagnostic_default_first_hit') === 1 : null,
            defaultCiphertextBytes: sum('diagnostic_read_default_first'),
            verifiedColumnPayloadBytes: sum('diagnostic_verified_column_payload'),
            verifiedColumnWrappedBytes: sum('diagnostic_verified_column_wrapped'),
            verifyColumnMs: stage('diagnostic_column_verify_start', 'diagnostic_column_verify_ready'),
            derivedDecryptedBytes: observe ? phases.filter(({ phase }) =>
                ['diagnostic_read_directory', 'diagnostic_read_default_first', 'diagnostic_read_columns', 'diagnostic_read_details'].includes(phase))
                .reduce((total, { count }) => total + count - 28, 0) : null,
            databaseBytesBefore: before, databaseBytesAfter: statSync(dbFile(state)).size,
            physicalReadBytes: phases.at(-1)?.physicalReadBytes ?? null,
            requests: [...requests], ...(expectedError ? { error: expectedError } : {}),
        };
        reportData.samples.push(entry);
        return { value, entry };
    }

    const parity = (left, right) => assert(isDeepStrictEqual(left, right), 'CLI result or exact aggregate changed');
    function tamper(path, slotCondition) {
        const db = new DatabaseSync(dbFile(path));
        try {
            const row = db.prepare('SELECT rowid, payload FROM client_state WHERE ' + slotCondition + ' LIMIT 1').get();
            assert(row, 'Expected the synthetic encrypted slot');
            const buffer = Buffer.from(row.payload);
            buffer[buffer.length - 1] ^= 1;
            db.prepare('UPDATE client_state SET payload = ? WHERE rowid = ?').run(buffer, row.rowid);
        } finally {
            db.close();
        }
    }

    function directoryWitness(path) {
        const db = new DatabaseSync(dbFile(path), { readOnly: true });
        try {
            const result = db.prepare("SELECT wrapped_key FROM client_state WHERE slot LIKE '%.diagnostic-cash-list.directory'").get();
            assert(result, 'No completed list directory');
            return Buffer.from(result.wrapped_key).toString('base64');
        } finally { db.close(); }
    }

    async function measureScale() {
        reportData.scaleCounts = scaleCounts;
        reportData.fixturePlainBytes = writeLedger(offline, old);
        assert(reportData.fixturePlainBytes >= 60_298_200 && reportData.fixturePlainBytes < 60_299_000);
        // The same full, already-committed encrypted state is the input to every variant.
        const coldBase = await run('initial-base', offline, null, []);
        const initial = await run('initial-build', offline, 'build', []);
        parity(coldBase.value, initial.value);
        assert(initial.entry.projectionBuildMs !== null);
        const cases = [
            { name: 'offline-first', online: false, options: [], observe: true },
            { name: 'offline-keyword-next', online: false, options: ['--keyword', 'orchard', '--start-index', '40'], observe: true },
            { name: 'same-version-first', online: true, options: [], observe: true },
            { name: 'same-version-keyword-next', online: true, options: ['--keyword', 'orchard', '--start-index', '40'], observe: true },
        ];
        for (const { name, online, options, observe } of cases) {
            network = online ? 'online' : 'offline';
            const sequence = [null, 'strict', 'strict', null];
            let first;
            for (const [index, mode] of sequence.entries()) {
                const before = mode === 'strict' ? directoryWitness(offline) : null;
                const sample = await run(name + '-plain-' + (index + 1), offline, mode, options, undefined, false);
                if (mode === 'strict') {
                    assert(directoryWitness(offline) === before, 'An unprobed strict read must not rebuild the directory');
                    sample.entry.sameDirectory = true;
                }
                first ??= sample.value;
                parity(first, sample.value);
                assert.equal(sample.value.offline, !online);
                assert.equal(sample.value.page.items.length, 20);
                assert.equal(sample.value.ledger_seq, old.ledger_seq);
                assert.equal(sample.entry.requests.length, online ? 2 : 0);
            }
            if (observe && !online) {
                const base = await run(name + '-base-witness', offline, null, options);
                const hit = await run(name + '-strict-witness', offline, 'strict', options);
                parity(base.value, hit.value);
                parity(first, hit.value);
                assert(hit.entry.hit && hit.entry.sourceStreamReads === 1 && hit.entry.fullOriginalDecodes === 0);
                assert.equal(hit.entry.originalCiphertextBytes, base.entry.originalCiphertextBytes);
                assert(hit.entry.columnBytes > 0 && hit.entry.detailBlocks > 0 && hit.entry.detailBlocks < 32);
                if (options.length > 0) {
                    assert(hit.value.page.total_count > 1000);
                    assert(hit.value.page.monthly_summaries.length > 1);
                }
            }
        }
        reportData.portableSqlite = {};
        const portable = fileURLToPath(new URL('./cash-list-portable-sqlite.mjs', import.meta.url));
        for (const operation of ['length', 'slice']) {
            const sample = await measureCommand(process.execPath, [portable, dbFile(offline), operation], {
                env, outputDir: root, label: 'sqlite-portable-' + operation, timeoutMs: 30_000,
            });
            assert.equal(sample.value.length, reportData.fixturePlainBytes + 28);
            reportData.portableSqlite[operation] = { ...sample.value, rssBytes: sample.rssBytes, ms: sample.ms };
        }
        const oldPath = join(root, 'refresh-old');
        const strictPath = join(root, 'refresh-strict');
        cpSync(offline, oldPath, { recursive: true });
        cpSync(offline, strictPath, { recursive: true });
        network = 'online';
        version = String(BigInt(old.ledger_seq) + 1n);
        // Keep private fixture generation and JSON assembly outside both measurements.
        snapshot = structuredClone(old);
        snapshot.ledger_seq = version;
        const changedId = coldBase.value.page.items[0].entry_id;
        snapshot.facts.cash_entries.find(entry => entry.id === changedId).note = 'Changed synthetic note';
        snapshotText = JSON.stringify(snapshot);
        const oldRefresh = await run('version-change-base', oldPath, null, []);
        const strictRefresh = await run('version-change-build', strictPath, 'strict', []);
        const removeTime = ({ synced_at, ...rest }) => rest;
        parity(removeTime(oldRefresh.value), removeTime(strictRefresh.value));
        assert.equal(strictRefresh.value.page.items[0].note, 'Changed synthetic note');
        assert(!strictRefresh.entry.hit && strictRefresh.entry.projectionBuildMs !== null);
        network = 'offline';
        const offlineUpdated = await run('updated-offline-strict', strictPath, 'strict', []);
        parity({ ...strictRefresh.value, offline: true }, offlineUpdated.value);
        assert(offlineUpdated.entry.hit);
        reportData.checks.scaleReadParity = true;
        reportData.checks.refreshParity = true;
    }

    function summarizeHeap(file) {
        if (!existsSync(file)) return null;
        const { snapshot, nodes, strings } = JSON.parse(readFileSync(file, 'utf8'));
        const { node_fields: fields, node_types: types } = snapshot.meta;
        const kind = fields.indexOf('type');
        const name = fields.indexOf('name');
        const size = fields.indexOf('self_size');
        assert(kind >= 0 && name >= 0 && size >= 0, 'Unrecognized V8 heap format');
        const objects = types[kind].indexOf('object');
        const result = { rows: 0, rowShallowBytes: 0, locations: 0 };
        for (let index = 0; index < nodes.length; index += fields.length) {
            if (nodes[index + kind] !== objects) continue;
            const type = strings[nodes[index + name]];
            if (type.includes('DiagnosticCashListRow')) {
                result.rows++;
                result.rowShallowBytes += nodes[index + size];
            }
            if (type.includes('CashListLocation')) result.locations++;
        }
        rmSync(file);
        return result;
    }

    async function measureColumns() {
        reportData.fixturePlainBytes = writeLedger(offline, old);
        const first = await run('columns-base-first', offline, null, []);
        const initial = await run('columns-build', offline, 'build', []);
        parity(first.value, initial.value);
        assert(initial.entry.projectionBuildMs !== null && first.value.page.next_cursor);
        const directory = directoryWitness(offline);
        const cases = [
            { name: 'first', options: [], accepted: 512 },
            { name: 'keyword-next', options: ['--keyword', 'orchard', '--start-index', '20'], accepted: 171 },
        ];
        for (const { name, options, accepted } of cases) {
            const base = options.length ? await run('columns-base-' + name, offline, null, options) : first;
            if (options.length) assert.equal(base.value.page.total_count, accepted);
            assert(base.value.page.monthly_summaries.length > 0);
            for (const [index, split] of [false, true, true, false, false, true].entries()) {
                const label = 'columns-' + name + '-' + (index + 1);
                const raw = join(root, label + '-columns.jsonl');
                const sample = await run(label, offline, 'strict', options, undefined, true, {
                    FT_DIAGNOSTIC_COLUMN_EVIDENCE: raw, FT_DIAGNOSTIC_COLUMN_SPLIT: split ? '1' : '0',
                });
                parity(base.value, sample.value);
                assert(sample.entry.hit && sample.entry.fullOriginalDecodes === 0 && sample.entry.sourceStreamReads === 1);
                const stages = {};
                for (const line of readFileSync(raw, 'utf8').trim().split('\n')) {
                    const { phase, ms, count } = JSON.parse(line);
                    assert(Number.isFinite(ms) && ms >= 0 && count > 0);
                    const stage = stages[phase] ??= { ms: 0, count: 0 };
                    stage.ms += ms;
                    stage.count += count;
                }
                const blockStages = ['sqlite_columns', 'authenticate_columns', 'utf8_columns',
                    ...(split ? ['json_tree', 'rows_from_tree'] : ['direct_decode'])];
                for (const stage of blockStages) assert.equal(stages[stage]?.count, 16);
                assert.equal(stages.filter?.count, 512);
                assert.equal(stages.keyword?.count ?? 0, options.length ? 512 : 0);
                assert.equal(stages.monthly?.count, accepted);
                assert.equal(sample.entry.columnBytes, 216760);
                sample.entry.decoder = split ? 'two-pass' : 'direct';
                sample.entry.columnStages = stages;
            }
        }
        for (const [name, options, total] of [
            ['cursor-next', ['--cursor', first.value.page.next_cursor], null],
            ['indexed-first', ['--start-index', '0'], 512],
        ]) {
            const base = await run('columns-' + name + '-base', offline, null, options);
            const hit = await run('columns-' + name + '-strict', offline, 'strict', options);
            parity(base.value, hit.value);
            assert(hit.entry.hit);
            assert.equal(hit.value.page.total_count ?? null, total);
        }
        assert(directoryWitness(offline) === directory, 'The timed strict runs must not rebuild the directory');
        const heap = await run('columns-heap-only', offline, 'strict', [], undefined, true, {
            FT_DIAGNOSTIC_COLUMN_EVIDENCE: join(root, 'heap-only.jsonl'),
            FT_DIAGNOSTIC_COLUMN_HEAP_DIR: root,
        });
        parity(first.value, heap.value);
        assert(heap.entry.hit);
        reportData.blockBoundary = {};
        for (const phase of ['diagnostic_column_block_before', 'diagnostic_column_block_loaded']) {
            reportData.blockBoundary[phase] = summarizeHeap(join(root, phase + '.heapsnapshot'));
        }
        // The snapshot's GC and serialization are outside the timing comparison.
        reportData.checks.fullPageExactAmountCountAndCursorParity = true;
        reportData.checks.originalArchiveStillAuthenticated = true;
        reportData.checks.sameDirectory = true;
    }

    async function compareColumnScope() {
        reportData.fixturePlainBytes = writeLedger(offline, old);
        const first = await run('scope-first-base', offline, null, [], undefined, false);
        const built = await run('scope-build', offline, 'build', []);
        parity(first.value, built.value);
        assert(built.entry.ciphertextBytesWritten > 0 && first.value.page.next_cursor);
        const directory = directoryWitness(offline);
        const cases = [
            ['first', [], null],
            ['keyword-next', ['--keyword', 'orchard', '--start-index', '20'], 171],
            ['cursor-next', ['--cursor', first.value.page.next_cursor], null],
            ['indexed-first', ['--start-index', '0'], 512],
        ];
        for (const [name, options, count] of cases) {
            const base = options.length ? await run('scope-' + name + '-original', offline, null, options, undefined, false) : first;
            assert.equal(base.value.page.total_count ?? null, count);
            const series = ['first', 'keyword-next'].includes(name) ? [false, true, true, false, false, true] : [false, true];
            for (const [index, scoped] of series.entries()) {
                const exact = await run('scope-' + name + '-' + (index + 1), offline, 'strict', options, undefined, false, {
                    FT_DIAGNOSTIC_COLUMN_SCOPE: scoped ? '1' : '0',
                });
                parity(base.value, exact.value);
                exact.entry.columnScope = scoped ? 'scoped' : 'inlined';
            }
        }
        reportData.blockBoundaries = {};
        for (const [name, flag] of [['inlined', '0'], ['scoped', '1']]) {
            const sample = await run('scope-heap-' + name, offline, 'strict', [], undefined, true, {
                FT_DIAGNOSTIC_COLUMN_EVIDENCE: join(root, 'scope-heap-' + name + '.jsonl'),
                FT_DIAGNOSTIC_COLUMN_HEAP_DIR: root,
                FT_DIAGNOSTIC_COLUMN_SCOPE: flag,
            });
            parity(first.value, sample.value);
            assert(sample.entry.hit && sample.entry.sourceStreamReads === 1 && sample.entry.columnBytes === 216760);
            const before = summarizeHeap(join(root, 'diagnostic_column_block_before.heapsnapshot'));
            const loaded = summarizeHeap(join(root, 'diagnostic_column_block_loaded.heapsnapshot'));
            reportData.blockBoundaries[name] = { before, loaded };
            if (before && loaded) {
                assert(before.locations === 20 && loaded.locations === 20);
                assert(loaded.rows >= 32, 'Heap decoder must identify the loaded 32-row block');
            }
        }
        assert(directoryWitness(offline) === directory, 'The scope comparison must not rebuild the directory');
        reportData.checks.fullPageExactAmountCountAndCursorParity = true;
        reportData.checks.originalArchiveStillAuthenticated = true;
        reportData.checks.sameDirectory = true;
    }

    async function compareDefaultPage() {
        const baseline = resolve(baselineDir, 'node_modules/.bin/ft');
        const compare = (label, state, candidate, options = [], observe = false, extras = {}) =>
            run(label, state, extras.mode ?? 'strict', options, extras.error, observe,
                { FT_DIAGNOSTIC_CASH_DEFAULT: candidate ? '1' : '0' },
                { binary: candidate ? ft : baseline, limit: extras.limit, zone: extras.zone });
        const clone = (source, name) => {
            const target = join(root, name);
            cpSync(source, target, { recursive: true });
            return target;
        };
        const keys = ['old', 'default'];
        reportData.fixturePlainBytes = writeLedger(offline, old);
        if (atScale) {
            reportData.scaleCounts = scaleCounts;
            assert(reportData.fixturePlainBytes >= 60_298_200 && reportData.fixturePlainBytes < 60_299_000);
        }
        const warmed = {};
        let oracle;
        for (const [index, variant] of ['old', 'default', 'default', 'old'].entries()) {
            const path = clone(offline, 'initial-' + index);
            const sample = await compare('initial-' + variant + '-' + index, path, variant === 'default');
            oracle ??= sample.value;
            parity(oracle, sample.value);
            warmed[variant] = path;
        }
        for (const variant of keys) {
            const sample = await compare('initial-witness-' + variant, clone(offline, 'initial-witness-' + variant),
                variant === 'default', [], true);
            assert(!sample.entry.hit && sample.entry.projectionBuildMs > 0);
            parity(oracle, sample.value);
        }
        const cases = [['offline-first', false, []], ['same-version-first', true, []]];
        if (!atScale) cases.push(['offline-keyword-next', false, ['--keyword', 'orchard', '--start-index', '20']]);
        for (const [label, online, options] of cases) {
            network = online ? 'online' : 'offline';
            let expected;
            for (const [index, variant] of ['old', 'default', 'default', 'old'].entries()) {
                const sample = await compare(label + '-' + variant + '-' + index, warmed[variant], variant === 'default', options);
                expected ??= sample.value;
                parity(expected, sample.value);
                assert.equal(sample.value.offline, !online);
                assert.equal(sample.value.page.items.length, 20);
                assert.equal(sample.entry.requests.length, online ? 2 : 0);
                if (options.length) assert.equal(sample.value.page.total_count, 171);
                else parity({ ...oracle, offline: !online }, sample.value);
            }
            for (const variant of keys) {
                const accelerated = variant === 'default' && options.length === 0;
                const state = warmed[variant];
                const witness = directoryWitness(state);
                const sample = await compare(label + '-witness-' + variant, state, variant === 'default', options, true);
                parity(expected, sample.value);
                assert(directoryWitness(state) === witness);
                assert(sample.entry.hit && sample.entry.defaultHit === accelerated && !sample.entry.fullOriginalDecodes);
                assert.equal(sample.entry.sourceStreamReads, 1);
                assert.equal(sample.entry.originalCiphertextBytes, reportData.fixturePlainBytes + 28);
                assert.equal(sample.entry.columnBytes > 0, !accelerated);
                assert.equal(sample.entry.verifiedColumnPayloadBytes > 0, accelerated);
            }
            const witnesses = reportData.samples.filter(sample => sample.label.startsWith(label + '-witness-'));
            if (!options.length) {
                assert.equal(witnesses[0].columnBytes, witnesses[1].verifiedColumnPayloadBytes);
                assert(witnesses[1].derivedDecryptedBytes < witnesses[0].derivedDecryptedBytes);
            }
        }
        if (atScale) {
            reportData.checks.defaultFirstBothModesExact = true;
            reportData.checks.sameSourceAuthAndDerivedColumnIntegrity = true;
            return;
        }
        network = 'offline';
        const strict = warmed.default;
        const otherCases = [
            [[], { limit: 1 }, true],
            [[], { limit: 32 }, true],
            [[], { limit: 50 }, true],
            [[], { zone: null }, true],
            [[], { zone: 'Asia/Shanghai' }, false],
            [['--cursor', oracle.page.next_cursor], {}, false],
            [['--start-index', '0'], {}, false],
            [['--hide-zero-amount', 'false'], {}, false],
        ];
        for (const [index, [options, extras, fast]] of otherCases.entries()) {
            const left = await compare('scope-old-' + index, warmed.old, false, options, false, extras);
            const right = await compare('scope-default-' + index, strict, true, options, true, extras);
            parity(left.value, right.value);
            assert(right.entry.hit && right.entry.defaultHit === fast);
            if (!fast) assert(right.entry.columnBytes > 0 && !right.entry.verifiedColumnPayloadBytes);
        }
        const oldReadsNew = await compare('old-package-on-new-directory', strict, false, [], true);
        const newReadsOld = await compare('new-package-on-old-directory', warmed.old, true, [], true);
        parity(oracle, oldReadsNew.value);
        parity(oracle, newReadsOld.value);
        for (const compatible of [oldReadsNew, newReadsOld]) assert(compatible.entry.hit && !compatible.entry.defaultHit);

        function alter(directory, sql) {
            const db = new DatabaseSync(dbFile(directory));
            try { assert.equal(db.prepare(sql).run().changes, 1); } finally { db.close(); }
        }
        const lastColumns = "slot LIKE '%.diagnostic-cash-list.%.columns.15'";
        const corruption = [
            ['last-column-body', path => tamper(path, lastColumns)],
            ['last-column-key', path => alter(path, "UPDATE client_state SET wrapped_key = zeroblob(60) WHERE " + lastColumns)],
            ['missing-last-column', path => alter(path, "DELETE FROM client_state WHERE " + lastColumns)],
            ['replace-last-column', path => alter(path, "UPDATE client_state SET payload=(SELECT payload FROM client_state WHERE slot LIKE '%.diagnostic-cash-list.%.columns.14') WHERE " + lastColumns)],
            ['selected-detail', path => tamper(path, "slot LIKE '%.diagnostic-cash-list.%.details.0'")],
            ['unselected-detail', path => tamper(path, "slot LIKE '%.diagnostic-cash-list.%.details.15'")],
        ];
        for (const [name, breakCache] of corruption) {
            for (const variant of keys) {
                const state = clone(warmed[variant], 'broken-' + name + '-' + variant);
                breakCache(state);
                const same = name === 'unselected-detail';
                const before = directoryWitness(state);
                const sample = await compare('corrupt-' + name + '-' + variant, state, variant === 'default', [], true);
                parity(oracle, sample.value);
                assert(sample.entry.hit === same && (directoryWitness(state) === before) === same);
                assert(sample.entry.defaultHit === (same && variant === 'default'));
            }
        }
        const brokenFirst = clone(strict, 'bad-sidecar');
        tamper(brokenFirst, "slot LIKE '%.diagnostic-cash-list.%.default-first'");
        const repaired = await compare('corrupt-default-page', brokenFirst, true, [], true);
        parity(oracle, repaired.value);
        assert(!repaired.entry.hit && repaired.entry.projectionBuildMs > 0);
        for (const variant of keys) {
            const sourceBad = clone(warmed[variant], 'source-bad-' + variant);
            tamper(sourceBad, 'length(slot) = 64');
            await compare('corrupt-source-' + variant, sourceBad, variant === 'default', [], true, { error: 'local_state_unreadable' });
        }

        network = 'online';
        version = String(BigInt(old.ledger_seq) + 1n);
        snapshot = structuredClone(old);
        snapshot.ledger_seq = version;
        snapshot.facts.cash_entries.find(entry => entry.id === oracle.page.items[0].entry_id).note = 'H10 synthetic revision';
        snapshotText = JSON.stringify(snapshot);
        let refreshed;
        const refreshedStates = {};
        const untimed = ({ synced_at, ...rest }) => rest;
        for (const [index, variant] of ['default', 'old', 'old', 'default'].entries()) {
            const state = clone(warmed[variant], 'refresh-' + index);
            const sample = await compare('refresh-' + variant + '-' + index, state, variant === 'default');
            assert.equal(sample.value.ledger_seq, version);
            assert.equal(sample.value.page.items[0].note, 'H10 synthetic revision');
            refreshed ??= sample.value;
            parity(untimed(refreshed), untimed(sample.value));
            refreshedStates[variant] = state;
        }
        for (const variant of keys) {
            const sample = await compare('refresh-witness-' + variant, clone(warmed[variant], 'refresh-witness-' + variant),
                variant === 'default', [], true);
            assert(!sample.entry.hit && sample.entry.projectionBuildMs > 0);
            parity(untimed(refreshed), untimed(sample.value));
        }
        network = 'offline';
        const updated = await compare('offline-new-version', refreshedStates.default, true, [], true);
        assert(updated.entry.defaultHit);
        parity({ ...untimed(refreshed), offline: true }, untimed(updated.value));
        network = 'online';
        version = String(BigInt(version) + 1n);
        const retained = directoryWitness(refreshedStates.default);
        await compare('failed-refresh', refreshedStates.default, true, [], true, { error: 'protocol_error' });
        network = 'offline';
        const recovered = await compare('offline-after-failed-refresh', refreshedStates.default, true, [], true);
        assert(recovered.entry.defaultHit && directoryWitness(refreshedStates.default) === retained);
        parity(updated.value, recovered.value);
        network = 'online';
        onlineSession = { ...session, active_workspace_id: null, workspaces: [] };
        await compare('online-revocation', refreshedStates.default, true, [], true, { error: 'workspace_forbidden' });
        reportData.checks.defaultAndPrecisePaths = true;
        reportData.checks.damagedColumnsAndDetailsMatchOldBehavior = true;
        reportData.checks.oldAndNewDirectoryCompatibility = true;
        reportData.checks.changedAndFailedVersionAndRevocation = true;
    }

    if (defaultPlan) {
        await compareDefaultPage();
    } else if (atScale) {
        await measureScale();
    } else if (columnsOnly) {
        await measureColumns();
    } else if (scopedOnly) {
        await compareColumnScope();
    } else {
        reportData.fixturePlainBytes = writeLedger(offline, old);
        const first = await run('first-cold-base', offline, null, []);
        const initialized = await run('first-build', offline, 'build', []);
        parity(first.value, initialized.value);
        assert(initialized.entry.projectionBuildMs !== null && initialized.entry.ciphertextBytesWritten > 0);

        const cases = [
            ['first', []],
            ['keyword-next', ['--keyword', 'orchard', '--start-index', '20']],
            ['pinned-next', ['--keyword', 'orchard', '--start-index', '20', '--ledger-seq', old.ledger_seq]],
            ['cursor-next', ['--cursor', first.value.page.next_cursor]],
        ];
        for (const [name, options] of cases) {
            const base = await run(name + '-base', offline, null, options);
            const hit = await run(name + '-strict', offline, 'strict', options);
            parity(base.value, hit.value);
            assert(hit.entry.hit && hit.entry.fullOriginalDecodes === 0 && hit.entry.sourceStreamReads === 1);
            assert.equal(hit.entry.originalCiphertextBytes, base.entry.originalCiphertextBytes);
            assert(hit.entry.detailBlocks > 0 && hit.entry.detailBlocks < 16 && hit.entry.columnBytes > 0);
        }
        for (const [mode, suffix] of [['strict', 'repeat'], ['fast', 'upper-bound']]) {
            const hit = await run('first-' + suffix, offline, mode, []);
            parity(first.value, hit.value);
            assert(hit.entry.hit);
            assert.equal(hit.entry.originalCiphertextBytes > 0, mode === 'strict');
        }

        const firstRepeat = await run('first-base-repeat', offline, null, []);
        parity(first.value, firstRepeat.value);

        const mixed = join(root, 'mixed');
        writeLedger(mixed, withTransfer(old));
        const transferOptions = ['--account', '20', '--hide-zero-amount', 'false', '--start-index', '0'];
        const transfer = await run('transfer-base', mixed, null, transferOptions);
        assert.equal(transfer.value.page.total_count, 1);
        assert(transfer.value.page.items[0].transfer && transfer.value.page.items[0].composition.includes('transfer_pair'));
        const transferBuilt = await run('transfer-build', mixed, 'build', transferOptions);
        const transferHit = await run('transfer-strict', mixed, 'strict', transferOptions);
        parity(transfer.value, transferBuilt.value);
        parity(transfer.value, transferHit.value);
        assert(transferHit.entry.hit);

        const deriveBad = join(root, 'derived-corrupt');
        cpSync(offline, deriveBad, { recursive: true });
        tamper(deriveBad, "slot LIKE '%.diagnostic-cash-list.%.details.0'");
        const repaired = await run('selected-block-corruption', deriveBad, 'strict', []);
        parity(first.value, repaired.value);
        assert(!repaired.entry.hit && repaired.entry.projectionBuildMs !== null);

        const sourceBad = join(root, 'original-corrupt');
        cpSync(offline, sourceBad, { recursive: true });
        tamper(sourceBad, 'length(slot) = 64');
        await run('original-corruption-base', sourceBad, null, [], 'local_state_unreadable');
        await run('original-corruption-strict', sourceBad, 'strict', [], 'local_state_unreadable');
        const onlyDirectory = await run('original-corruption-fast', sourceBad, 'fast', []);
        assert(onlyDirectory.entry.hit && onlyDirectory.entry.originalCiphertextBytes === 0);
        parity(first.value, onlyDirectory.value);
        reportData.checks.fastMissesOriginalCiphertextTamper = true;

        const refreshBase = join(root, 'refresh-base');
        const refreshDerived = join(root, 'refresh-derived');
        cpSync(offline, refreshBase, { recursive: true });
        cpSync(offline, refreshDerived, { recursive: true });
        network = 'online';
        const online = await run('same-version-strict', refreshDerived, 'strict', []);
        assert(online.entry.hit && online.value.offline === false);
        assert(!online.entry.requests.includes('/api/v1/ledger/snapshot'));
        version = String(BigInt(old.ledger_seq) + 1n);
        await run('failed-new-version', refreshDerived, 'strict', [], 'protocol_error');
        network = 'offline';
        const recovered = await run('offline-after-failed-version', refreshDerived, 'strict', []);
        assert(recovered.entry.hit);
        parity(first.value, recovered.value);
        network = 'online';
        snapshot = structuredClone(old);
        snapshot.ledger_seq = version;
        snapshot.facts.cash_entries.find(entry => entry.id === first.value.page.items[0].entry_id).note = 'Synthetic edit';
        const changedBase = await run('refresh-base', refreshBase, null, []);
        const changedDerived = await run('refresh-build', refreshDerived, 'strict', []);
        const untimed = ({ synced_at, ...rest }) => rest;
        parity(untimed(changedBase.value), untimed(changedDerived.value));
        assert.equal(changedDerived.value.ledger_seq, version);
        assert.equal(changedDerived.value.page.items[0].note, 'Synthetic edit');
        assert(!changedDerived.entry.hit && changedDerived.entry.projectionBuildMs !== null);
        network = 'offline';
        const after = await run('new-version-offline-hit', refreshDerived, 'strict', []);
        parity({ ...changedDerived.value, offline: true }, after.value);
        assert(after.entry.hit && after.entry.sourceStreamReads === 1);
        const otherUser = join(root, 'other-user');
        cpSync(offline, otherUser, { recursive: true });
        process.env.FT_CLI_STATE_DIR = otherUser;
        process.env.FT_CLI_STORAGE_KEY = key;
        const otherStore = installed.openStore(origin, false);
        try {
            otherStore.write('session', JSON.stringify({ token, session: { ...session, user: { email: 'other@example.invalid' } } }));
        } finally {
            otherStore.close(true);
        }
        await run('other-user-same-workspace', otherUser, 'strict', [], 'offline_sync_required');
        network = 'online';
        onlineSession = { ...session, active_workspace_id: null, workspaces: [] };
        await run('online-revocation', refreshDerived, 'strict', [], 'workspace_forbidden');
        reportData.checks.strictParity = true;
        reportData.checks.failedRefreshKeptOriginal = true;
        reportData.checks.selectedBlockCorruptionRebuilt = true;
        reportData.checks.transferAndScopeParity = true;
    }
} finally {
    try {
        writeFileSync(report, JSON.stringify(reportData, null, 2));
    } finally {
        try {
            await new Promise(resolve => api.close(resolve));
        } finally {
            rmSync(root, { recursive: true, force: true });
        }
    }
}
