import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { request } from 'node:http';
import { performance } from 'node:perf_hooks';
import { gunzipSync } from 'node:zlib';

function getReceiptPage(origin, userHeaders) {
    return new Promise((resolve, reject) => {
        const http = request(origin, { headers: userHeaders, signal: AbortSignal.timeout(30_000) }, response => {
            const parts = [];
            response.on('data', part => parts.push(part));
            response.once('error', reject);
            response.once('end', () => resolve({
                status: response.statusCode, headers: response.headers, wire: Buffer.concat(parts),
            }));
        });
        http.once('error', reject);
        http.end();
    });
}

export async function compareReceiptNormalization({
    activeWorkspace, key, originalReceipt, credentials, runBackend, writeSample,
}) {
    const baseline = process.env.FT_PERF_RECEIPT_NORMALIZATION_BASELINE;
    const candidate = process.env.FT_PERF_RECEIPT_NORMALIZATION_CANDIDATE;
    assert.ok(baseline && candidate && baseline !== candidate);
    const samples = [];
    const budget = { increaseBytes: 32 * 1024 ** 2, absoluteBytes: 512 * 1024 ** 2 };
    const knownChunks = [
        ['header', 0, 0, 1, 1, 0, 0],
        ['transactions', 0, 0, 3000, 3000, 0, 0],
        ['source_bindings', 0, 0, 9000, 8192, 0, 0],
    ].map(chunk => chunk.join(':')).join(',');
    for (const [index, [arm, installation]] of [
        ['baseline', baseline], ['candidate', candidate], ['candidate', candidate], ['baseline', baseline],
    ].entries()) {
        await runBackend(installation, index, async ({ origin, memory, queryStats }) => {
            const login = await fetch(new URL('/api/v1/auth/login', origin), {
                method: 'POST', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(credentials), signal: AbortSignal.timeout(30_000),
            });
            assert.equal(login.status, 200, 'Recovery fixture login failed');
            const session = await login.json();
            assert.ok(typeof session.access_token === 'string');
            const authorization = { Authorization: 'Bearer ' + session.access_token };
            const accountSelection = await fetch(new URL('/api/v1/auth/workspaces/' + activeWorkspace + '/select', origin), {
                method: 'POST', headers: authorization, signal: AbortSignal.timeout(30_000),
            });
            assert.equal(accountSelection.status, 200, 'Recovery fixture workspace select failed');
            assert.equal((await accountSelection.json()).active_workspace_id, activeWorkspace);
            for (let read = 0; read < 5; read++) {
                const response = await fetch(new URL('/api/v1/accounts?workspace_id=' + activeWorkspace, origin), {
                    headers: authorization, signal: AbortSignal.timeout(30_000),
                });
                assert.equal(response.status, 200, 'Recovery fixture prewarm failed');
                await response.arrayBuffer();
            }
            const endpoint = new URL('/api/v1/cash-import/write-set/receipt/pages', origin);
            endpoint.searchParams.set('workspace_id', activeWorkspace);
            const headers = {
                ...authorization, 'idempotency-key': key,
                'accept-encoding': 'gzip', 'x-ft-read-page-bundle': '1',
            };
            const pgBefore = await queryStats();
            const window = memory.start();
            const start = performance.now();
            let response;
            let peakBytes;
            try {
                response = await getReceiptPage(endpoint, headers);
            } finally {
                peakBytes = window.finish();
            }
            const wallMs = performance.now() - start;
            const pgAfter = await queryStats();
            assert.equal(response.status, 200, 'Recovery receipt page request failed');
            assert.equal(response.headers['content-encoding'], 'gzip');
            assert.equal(response.headers['x-ft-read-page-chunks'], knownChunks);
            const decoded = gunzipSync(response.wire);
            const page = JSON.parse(decoded);
            assert.equal(page.workspace_id, activeWorkspace);
            assert.equal(page.receipt_id, originalReceipt);
            assert.equal(page.ledger_seq, '2');
            assert.deepEqual(page.more_chunks.at(-1).next,
                { section: 'source_bindings', offset: 8192, fragment_offset: 0 });
            const sample = {
                arm, wallMs, baselineBytes: window.baselineBytes, peakBytes,
                increaseBytes: peakBytes - window.baselineBytes,
                wireBytes: response.wire.length, decodedBytes: decoded.length, chunks: knownChunks,
                wireSha256: createHash('sha256').update(response.wire).digest('hex'),
                decodedSha256: createHash('sha256').update(decoded).digest('hex'),
                postgres: Object.fromEntries(Object.entries(pgAfter).map(([phase, stat]) => [
                    phase, { calls: stat.calls - pgBefore[phase].calls, ms: stat.ms - pgBefore[phase].ms },
                ])),
            };
            sample.withinBudget = sample.increaseBytes <= budget.increaseBytes && peakBytes <= budget.absoluteBytes;
            samples.push(sample);
            await writeSample({ budget, samples });
            assert.equal(sample.postgres.metadata.calls, 3);
            assert.equal(sample.postgres.items.calls, 2);
            assert.equal(sample.wireSha256, samples[0].wireSha256);
            assert.equal(sample.decodedSha256, samples[0].decodedSha256);
        });
    }
}
