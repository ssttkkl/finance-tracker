from pathlib import Path
import sys
p=Path(sys.argv[1])
s=p.read_text()
a="concurrent = false } = {}) => {"
assert s.count(a)==1
s=s.replace(a,"concurrent = false, phaseFile = null } = {}) => {")
a="checkpointPage: checkpoints !== null && ['cold-snapshot','refreshed-snapshot'].includes(flow)"
assert s.count(a)==1
s=s.replace(a,"checkpointPage: flow === 'cold-snapshot' || checkpoints !== null && flow === 'refreshed-snapshot'")
a="env: { ...cliEnv, FT_CLI_STATE_DIR: state, ...(flow ? {"
assert s.count(a)==1
s=s.replace(a,"env: { ...cliEnv, FT_CLI_STATE_DIR: state, ...(phaseFile ? { FT_DIAGNOSTIC_CASH_PHASES: phaseFile } : {}), ...(flow ? {")
a="        const useCheckpoint = isolated && checkpoints;"
assert s.count(a)==1
s=s.replace(a,"""        {
        const openDiagnosticStore = (await import(pathToFileURL(installedHost))).openStore;
        process.env.FT_CLI_STATE_DIR = coldState;
        process.env.FT_CLI_STORAGE_KEY = cliEnv.FT_CLI_STORAGE_KEY;
        const verifyCold = openDiagnosticStore(cliEnv.FT_CLI_SERVER, false);
        assert.ok(!verifyCold.error);
        try {
            const persisted = JSON.parse(verifyCold.read('session'));
            const slot = verifyCold.workspaceSlot(persisted.token, persisted.session.user.email, workspace);
            assert.equal(verifyCold.readLedgerManifest(slot), null);
            assert.equal(verifyCold.read(slot), null);
        } finally { verifyCold.close(false); }

        const args = ['cash', 'list', '--limit', '20', ...scope];
        const measured = await run(args, {
            state: coldState, flow: 'cold-snapshot', phaseFile: join(evidenceDir,'cold-cash-scalars.jsonl'),
        });
        const capture = requestReports.at(-1);
        readCashList(measured.value, workspace, '2', false);
        assert.equal(snapshots(firstStart), 1);
        assert.deepEqual(capture.errors, []);
        const pages = capture.requests.filter(row => row.route === 'snapshotPage');
        assert.equal(pages.length, 16);
        for (const page of pages) {
            assert.match(page.responseSha256, /^[0-9a-f]{64}$/);
            assert.ok(page.responseDecodedBytes > 0);
        }
        await record('large.cash-first', measured, { ledgerSeq: '2', snapshotDownloads: 1, rows: 20 });
        await closeServer(proxy);
        const offlineStart = observed.length;
        const offline = await run(args, { state: coldState });
        readCashList(offline.value, workspace, '2', true);
        assert.deepEqual(offline.value.page, measured.value.page);
        assert.equal(observed.length, offlineStart);
        const digest = createHash('sha256').update(JSON.stringify(measured.value.page)).digest('hex');
        checks.coldCashDiagnostic = { pages: pages.length, firstPageSha256: digest, offlineMs: offline.ms,
            offlineRssBytes: offline.rssBytes, offlineRequests: 0, originalPosted: serverFacts.posted,
            relationCount: serverFacts.exactPairs, duplicates: receipt.summary.duplicate };
        checks.completed = true;
        return;
        }

"""+a)
p.write_text(s)
