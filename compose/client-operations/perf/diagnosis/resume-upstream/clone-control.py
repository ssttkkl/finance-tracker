import sys
from pathlib import Path

tree = Path(sys.argv[1])
perf = tree / "compose/client-operations/perf"

def replace(name, before, after):
    path = perf / name
    text = path.read_text()
    assert text.count(before) == 1, (name, before, text.count(before))
    path.write_text(text.replace(before, after))

bench = "large-bench.mjs"
replace(bench, "    await mkdir(outputDir);", '''    await mkdir(outputDir);
    const checkpoint = process.env.FT_RESUME_CHECKPOINT;
    const checkpointMode = process.env.FT_RESUME_CHECKPOINT_MODE;
    assert.ok(checkpoint && ['seed', 'restore'].includes(checkpointMode));''')
replace(bench, "        assert.equal(psql(['-c', \"select count(*) from pg_tables where schemaname = 'public'\"]), '0',\n            'The performance database must have an empty public schema');", '''        if (checkpointMode === 'seed')
            assert.equal(psql(['-c', "select count(*) from pg_tables where schemaname = 'public'"]), '0');''')
start = "        const diagnosticFixture = process.env.FT_PERF_WORKSPACE_DIAGNOSTIC_FIXTURE;"
end = "        evidence.fixture = manifest;"
path = perf / bench
text = path.read_text()
a, b = text.index(start), text.index(end) + len(end)
path.write_text(text[:a] + "        const manifest = null;" + text[b:])
replace(bench, "        const proxyPort = await listen(proxy, isolated && checkpoints ? checkpoints.checkpoint.port : 0);",
    "        const proxyPort = await listen(proxy, Number(process.env.FT_RESUME_PROXY_PORT));")

replace(bench, "        const email = `synthetic-${randomUUID()}@example.test`;", '''        if (checkpointMode === 'restore') {
            const { recoverable, email } = JSON.parse(await readFile(join(checkpoint, 'scope.json'), 'utf8'));
            await cp(join(checkpoint, 'state'), primaryState, { recursive: true });
            const memory = serviceMemory.start();
            let peak;
            let accepted;
            let recovery;
            try {
                accepted = await run(recoverable.args, { flow: 'confirm-no-wait' });
                recovery = await run(['import', 'resume', recoverable.key, ...recoverable.controlScope], { flow: 'resume' });
            } finally {
                peak = memory.finish();
            }
            const resumed = recovery.value;
            assert.ok(['accepted', 'running'].includes(accepted.value.status));
            assert.equal(accepted.value.operation_id, recoverable.key);
            assert.equal(resumed.batch_id, recoverable.key);
            assert.equal(resumed.items_complete, true);
            assert.equal(resumed.receipt.committed, true);
            assert.equal(resumed.receipt.summary.created_posted, 3000);
            assert.equal(resumed.receipt.write_set_result.transactions.length, 3000);
            assert.equal(resumed.receipt.write_set_result.source_bindings.length, 9000);
            const entries = resumed.receipt.write_set_result.entries;
            assert.equal(entries.length, 3000);
            assert.equal(new Set(entries.map(item => item.id)).size, 3000);
            assert.ok(entries.every(item => /^[0-9a-f-]{36}$/.test(item.id)));
            const recovered = await sampleConfirmDatabase(psqlArgs, recoverable.controlWorkspace, email, recoverable.key);
            assert.equal(recovered.originalReceipt?.id, resumed.receipt.receipt_id);
            assert.equal(recovered.ledgerSeq, '2');
            const posts = observed.filter(a => a.path === '/api/v1/cash-import/write-set' && a.method === 'POST');
            assert.equal(posts.length, 1);
            assert.equal(posts[0].key, recoverable.key);
            assert.equal(posts[0].status, 202);
            assert.match(posts[0].resumeSha256, /^[0-9a-f]{64}$/);
            const position = observed.length;
            await closeServer(proxy);
            const rows = [];
            for (let offset = 0; offset < 3000; offset += 200) {
                const page = (await run(['import', 'result', recoverable.key, '--kind', 'row',
                    '--limit', '200', '--offset', String(offset), ...recoverable.controlScope], { flow: null })).value.page;
                assert.equal(page.items.length, 200);
                rows.push(...page.items);
            }
            assert.ok(rows.every(row => row.result_kind === 'row' && row.outcome === 'created'));
            const relations = (await run(['import', 'result', recoverable.key, '--kind', 'relation',
                ...recoverable.controlScope], { flow: null })).value.page;
            assert.deepEqual(relations.items, []);
            assert.equal(observed.length, position);
            assert.deepEqual(resumed.page.items, rows.slice(0, resumed.page.items.length));
            const summary = { ...resumed, receipt: { ...resumed.receipt, receipt_id: null, created_at: null,
                write_set_result: { ...resumed.receipt.write_set_result,
                    entries: entries.map(item => ({ ...item, id: item.root_transaction_id })) } } };
            evidence.resumeControl = {
                requestBytes: posts[0].bytes, requestSha256: posts[0].resumeSha256,
                completedResultSha256: createHash('sha256').update(JSON.stringify({summary, rows, relations})).digest('hex'),
                service: { method:memory.method, baselineBytes:memory.baselineBytes, peakBytes:peak },
            };
            checks.controls = { recovered: true };
            await record('large.resume', recovery, { receiptVerified:true, complete:true, created:3000 });
            return;
        }

        const email = `synthetic-${randomUUID()}@example.test`;''')
path = perf / bench
text = path.read_text()
a = text.index("            const recoverable = await prepareControl('resume');")
b = text.index("            await run(['workspace', 'use', workspace]);", a) + len("            await run(['workspace', 'use', workspace]);")
path.write_text(text[:a] + '''            const recoverable = await prepareControl('resume');
            await mkdir(checkpoint, { recursive:true, mode:0o700 });
            await cp(primaryState, join(checkpoint, 'state'), { recursive:true });
            await writeFile(join(checkpoint, 'scope.json'), JSON.stringify({ recoverable, email }), { mode:0o600 });
            return;''' + text[b:])

replace("large-support.mjs", "import { execFile }", "import { createHash } from 'node:crypto';\nimport { execFile }")
replace("large-support.mjs", "        incoming.on('data', chunk => { observation.bytes += chunk.length; });", '''        const resumeDigest = confirm && process.env.FT_RESUME_CHECKPOINT_MODE === 'restore' ? createHash('sha256') : null;
        incoming.on('data', chunk => { observation.bytes += chunk.length; resumeDigest?.update(chunk); });
        incoming.on('end', () => { if (resumeDigest) observation.resumeSha256 = resumeDigest.digest('hex'); });''')
