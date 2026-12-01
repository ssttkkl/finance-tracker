from pathlib import Path
import sys
p=Path(sys.argv[1])
s=p.read_text()
anchor="...process.env, NODE_EXTRA_CA_CERTS: certPath,"
assert s.count(anchor)==1
s=s.replace(anchor,anchor+"""\n            FT_REVIEW_SCALARS: '',""")
anchor="FT_PERF_CLIENT_REQUEST_CLOCK: clocksPath,"
assert s.count(anchor)==1
s=s.replace(anchor,anchor+"""
                        ...(flow === 'review' ? {
                            NODE_OPTIONS: `--import=${new URL('./client-request-clock.mjs', import.meta.url).href} --import=${new URL('./review-scalars.mjs', import.meta.url).href}`,
                            FT_REVIEW_SCALARS: join(evidenceDir, 'review-scalars.jsonl'),
                        } : {}),""")
anchor='        const confirmation = {'
assert s.count(anchor)==1
s=s.replace(anchor,"""        const persistedReview = await run(['import', 'items', batch, '--status', 'confirmed', '--limit', '1', ...scope], { flow: null });
        assert.equal(persistedReview.value.items.length, 1);
        const verify = await sampleConfirmDatabase(psqlArgs, workspace, email, batch);
        assert.equal(verify.ledgerSeq, '1');
        assert.equal(verify.originalReceipt, null);
        assert.match(workspace, /^[0-9a-f-]{36}$/);
        assert.equal(psql(['-c', `SELECT count(*) FROM cash_transactions WHERE workspace_id = '${workspace}'`]), '0');
        assert.equal(writeRequests(batch).length, 0);
        const readback = (await import(pathToFileURL(installedHost))).openStore;
        process.env.FT_CLI_STATE_DIR = primaryState;
        process.env.FT_CLI_STORAGE_KEY = cliEnv.FT_CLI_STORAGE_KEY;
        const reviewStore = readback(cliEnv.FT_CLI_SERVER, false);
        assert.ok(!reviewStore.error);
        try {
            const suffix = `.${batch}.file.reviewed`;
            const slot = reviewStore.slots('').find(key => key.endsWith(suffix));
            assert.ok(slot);
            const parent = slot.slice(0, -'.file.reviewed'.length);
            const stored = JSON.parse(reviewStore.read(slot));
            const batchBody = JSON.parse(reviewStore.read(parent));
            const history = JSON.parse(batchBody.review);
            assert.equal(history.version, 2);
            assert.match(history.conclusion, /^[0-9a-f]{64}$/);
            const request = stored.command.request;
            assert.equal(Buffer.byteLength(request), 65403881);
            const index = JSON.parse(reviewStore.read(parent + '.file.display-v1'));
            const blocks = reviewStore.slots(parent + '.file.display-v1.block.');
            assert.ok(index.blocks > 0);
            assert.equal(blocks.length, index.blocks);
            const checksum = createHash('sha256');
            let maxBlockBytes = 0, blockBytes = 0;
            for (const key of blocks) {
                const text = reviewStore.read(key);
                assert.ok(text.length > 0);
                const size = Buffer.byteLength(text);
                checksum.update(text);
                blockBytes += size;
                maxBlockBytes = Math.max(maxBlockBytes, size);
            }
            checks.reviewContents = { requestBytes: Buffer.byteLength(request), requestSha256: createHash('sha256').update(request).digest('hex'),
                historyBytes: Buffer.byteLength(batchBody.review), conclusion: history.conclusion, blockCount: blocks.length,
                blockBytes, maxBlockBytes, blockSha256: checksum.digest('hex'), zeroPost: true };
        } finally { reviewStore.close(false); }
        evidence.reviewOnlyComplete = true;
        checks.completed = true;
        return;

"""+anchor)
p.write_text(s)
