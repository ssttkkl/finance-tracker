from pathlib import Path
import sys

checkout = Path(sys.argv[1])
perf = checkout / 'compose/client-operations/perf'
bench = perf / 'large-bench.mjs'
s = bench.read_text()
before = '    const backend = resolve('
s = s.replace(before, """    const ingressArm = process.env.FT_INGRESS_MODE;
    const ingressSeed = process.env.FT_INGRESS_SEED;
"""+before,1)
s = s.replace('        assert.equal(psql([\'-c\', "select count(*) from pg_tables where schemaname = \'public\'"]), \'0\',',
  '        if (ingressArm !== "restore") assert.equal(psql([\'-c\', "select count(*) from pg_tables where schemaname = \'public\'"]), \'0\',',1)
i = s.index('        const diagnosticFixture =')
j = s.index('        const keyPath =',i)
s = s[:i] + '        if (ingressArm !== "restore") {\n' + s[i:j].replace('const manifest =','const manifest =') + '        }\n        const manifest = evidence.fixture;\n\n' + s[j:]
s = s.replace("isolated && checkpoints ? checkpoints.checkpoint.port : 0);",
  "ingressArm ? Number(process.env.FT_INGRESS_PROXY_PORT) : (isolated && checkpoints ? checkpoints.checkpoint.port : 0));",1)
i = s.index('        const email = `synthetic-')
s = s[:i]+'''        if (ingressArm === 'restore') {
            const { email, workspace, batch, revision } = JSON.parse(await readFile(join(ingressSeed, 'scope.json'), 'utf8'));
            await cp(join(ingressSeed, 'state'), primaryState, { recursive: true });
            const scope = ['--workspace', workspace];
            const prewarmState = join(work, 'state-prewarm');
            const prewarm = { state: prewarmState };
            const session = await run(['auth', 'login', '--email', email, '--password-stdin'], { ...prewarm, input: testPassword });
            assert.equal(session.value.active_workspace_id, workspace);
            for (let i = 0; i < 5; i++) await run(['account', 'list', ...scope], prewarm);
            beginRequestRss = openSerialRssWindows(() => serviceMemory.start());
            const accepted = await run(['import', 'confirm', batch, '--review', revision, ...scope]);
            const receipt = archiveAssertions(accepted.value, batch);
            const writes = observed.filter(item => item.path === '/api/v1/cash-import/write-set' && item.method === 'POST');
            assert.equal(writes.length, 1);
            assert.equal(writes[0].key, batch);
            assert.equal(writes[0].status, 202);
            assert.ok(writes[0].sha256);
            const saved = await sampleConfirmDatabase(psqlArgs, workspace, email, batch);
            assert.equal(saved.originalReceipt?.id, receipt.receipt_id);
            assert.equal(saved.ledgerSeq, '2');
            const facts = JSON.parse(psql(['-v', `workspace=${workspace}`, '-v', `receipt=${receipt.receipt_id}`,
                '-f', join(perfDirectory, 'large-receipt.sql')]));
            assert.equal(facts.posted, expected.posted);
            assert.equal(facts.cny, 12719);
            assert.equal(facts.usd, 5);
            assert.equal(facts.drafts, 0);
            assert.equal(facts.missingNativeIds, expected.missingIds);
            assert.equal(facts.relations, expected.relations);
            assert.equal(facts.exactPairs, expected.relations);
            assert.deepEqual(facts.pairIds, receipt.write_set_result.relations.map(relation => relation.id).sort());
            assert.deepEqual(facts.receipts, [{ id: receipt.receipt_id, idempotency_key: batch }]);
            assert.deepEqual(facts.rowOutcomes, { created: expected.posted });
            await record('large.confirm', accepted, { submittedBytes: writes[0].bytes, submitSha256: writes[0].sha256, created: facts.posted });
            const cold = await run(['auth', 'login', '--email', email, '--password-stdin'], { input: testPassword, state: coldState });
            assert.equal(cold.value.active_workspace_id, workspace);
            const read = await run(['cash', 'list', '--limit', '20', ...scope], { state: coldState, flow: 'cold-snapshot' });
            const items = readCashList(read.value, workspace, '2', false);
            assert.equal(items.length, 20);
            await record('large.cash-first', read, { ledgerSeq: '2', rows: items.length });
            checks.completed = true;
            return;
        }

'''+s[i:]
i = s.index('        const confirmation = {')
s = s[:i]+'''        if (ingressArm === 'seed') {
            await mkdir(ingressSeed, { recursive: true, mode: 0o700 });
            await cp(primaryState, join(ingressSeed, 'state'), { recursive: true });
            await writeFile(join(ingressSeed, 'scope.json'),
                JSON.stringify({ email, workspace, batch, revision: review.value.review_revision }));
            checks.completed = true;
            return;
        }

'''+s[i:]
bench.write_text(s)
proxy = perf/'large-support.mjs'
s=proxy.read_text()
s="import { createHash } from 'node:crypto';\n"+s
k='            observation.events = [];'
s=s.replace(k,k+'''
            if (process.env.FT_INGRESS_MODE === 'restore') {
                const digest = createHash('sha256');
                incoming.on('data', chunk => digest.update(chunk));
                incoming.on('end', () => { observation.sha256 = digest.digest('hex'); });
            }''',1)
proxy.write_text(s)
