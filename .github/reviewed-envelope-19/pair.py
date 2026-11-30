"""Run the real maximum confirmation with sealed clients and isolated peak probes."""
import sys
from pathlib import Path

path = Path(sys.argv[1])
source = path.read_text()


def replace(anchor, replacement):
    global source
    assert source.count(anchor) == 1, anchor
    source = source.replace(anchor, replacement)


replace("    const psqlArgs =", """    const candidateCli = process.env.FT_CONFIRM_CANDIDATE_CLI;
    const baselineProbeCli = process.env.FT_CONFIRM_BASELINE_PROBE_CLI;
    const candidateProbeCli = process.env.FT_CONFIRM_CANDIDATE_PROBE_CLI;
    assert.ok(candidateCli && baselineProbeCli && candidateProbeCli);
    let nextCli = null;
    let tracePath = null;
    const psqlArgs =""")
replace("await measureCommand(ft,", "await measureCommand(nextCli ?? ft,")
replace("env: { ...cliEnv, FT_CLI_STATE_DIR: state, ...(flow ? {",
        "env: { ...cliEnv, FT_CLI_STATE_DIR: state, ...(tracePath ? { FT_CONFIRM_CLIENT_TRACE: tracePath } : {}), ...(flow ? {")
replace("        if (!legacyComparison) {\n            const [, controlCsv]", "        if (!candidateCli && !legacyComparison) {\n            const [, controlCsv]")
replace("        const confirmation = {", """        // Identical seed and origin for every process, with independent mutable SQLite and PostgreSQL state.
        async function stopBackend() {
            const finished = once(server, 'exit');
            process.kill(-server.pid, 'SIGTERM');
            const timer = setTimeout(() => {
                if (server.exitCode === null && server.signalCode === null) process.kill(-server.pid, 'SIGKILL');
            }, 5000).unref();
            await finished;
            clearTimeout(timer);
        }
        await stopBackend();
        const admin = new URL(dbUrl);
        admin.pathname = '/postgres';
        const sourceName = new URL(dbUrl).pathname.slice(1);
        assert.match(sourceName, /^[a-z0-9_]+_test$/);
        const arms = [
            { name: 'baseline', cli: ft, probe: false },
            { name: 'candidate', cli: candidateCli, probe: false },
            { name: 'baseline-probe', cli: baselineProbeCli, probe: true },
            { name: 'candidate-probe', cli: candidateProbeCli, probe: true },
        ];
        const seedSha256 = await sha256(join(primaryState, 'client.sqlite'));
        const armBudget = [];
        evidence.armBudget = armBudget;
        for (const { name: arm, cli, probe } of arms) {
        const state = join(work, 'envelope-' + arm);
        await cp(primaryState, state, { recursive: true });
        assert.equal(await sha256(join(state, 'client.sqlite')), seedSha256);
        const database = 'ft_confirm_envelope_' + arm.replace('-', '_') + '_test';
        tool('psql', ['-XqAt', '-v', 'ON_ERROR_STOP=1', '--dbname', admin.href,
            '-c', `CREATE DATABASE ${database} TEMPLATE ${sourceName}`]);
        const target = new URL(dbUrl);
        target.pathname = '/' + database;
        psqlArgs[psqlArgs.length - 1] = target.href;
        nextCli = cli;
        server = await startMeasured(productionEntry, [], { FT_DATABASE_URL: target.href });
        for (let i = 0; i < 3; i++) await run(['account', 'list', ...scope], { state, flow: null });
        tracePath = probe ? join(evidenceDir, `${arm}.phases.jsonl`) : null;
        observed.length = 0;
        const confirmation = {""")
replace("        checks.confirm = confirmation;", "        checks[`confirm_${arm}`] = confirmation;")
replace("confirm = await run(['import', 'confirm', batch, '--review', review.value.review_revision, ...scope]);",
        "confirm = await run(['import', 'confirm', batch, '--review', review.value.review_revision, ...scope], { state, flow: null });")
replace("        const receipt = archiveAssertions(confirm.value, batch);", """        tracePath = null;
        const receipt = archiveAssertions(confirm.value, batch);""")
replace("await record('large.confirm', confirm, {", "await record(`large.confirm.${arm}`, confirm, {")
replace("        const result = await run(['import', 'result', batch, ...scope]);",
        "        const result = await run(['import', 'result', batch, ...scope], { state, flow: null });")
replace("        ])).value.page;\n        assert.equal(tail.nextAfter",
        "        ], { state, flow: null })).value.page;\n        assert.equal(tail.nextAfter")
replace("        const batches = await run(['import', 'batches', ...scope]);",
        "        const batches = await run(['import', 'batches', ...scope], { state, flow: null });")
replace("        const firstStart = observed.length;", """        if (!probe) {
            proxy.closeAllConnections();
            await closeServer(proxy);
            const offline = await run(['import', 'result', batch, ...scope], { state, flow: null });
            assert.deepEqual(offline.value, confirm.value);
            const offlineResume = await run(['import', 'resume', batch, ...scope], { state, flow: null });
            assert.deepEqual(offlineResume.value, confirm.value);
            await listen(proxy, proxyPort);
        }
        const submitReceived = writes[0].events.find(event => event.event === 'proxy_received_post');
        const submitAccepted = writes[0].events.find(event => event.event === 'proxy_reply_complete');
        const workerReceipt = confirmation.databaseDuring.find(sample => sample.originalReceipt?.id === receipt.receipt_id);
        assert.ok(submitReceived && submitAccepted);
        assert.ok(confirmation.databaseDuring.some(sample => sample.finished?.monotonicMs >= submitAccepted.monotonicMs &&
            sample.originalReceipt === null));
        assert.ok(workerReceipt, 'confirmation must wait for real PostgreSQL work');
        armBudget.push({ arm, probe, bytes: writes[0].bytes, sha256: writes[0].sha256,
            posted: serverFacts.posted, relations: serverFacts.exactPairs, reviewStateSha256: seedSha256,
            afterSubmitTo202Ms: submitAccepted.monotonicMs - submitReceived.monotonicMs,
            after202ToOriginalReceiptObservedMs: workerReceipt.finished.monotonicMs - submitAccepted.monotonicMs,
            offlineArchiveReopened: !probe });
        await stopBackend();
        tool('psql', ['-XqAt', '-v', 'ON_ERROR_STOP=1', '--dbname', admin.href, '-c', `DROP DATABASE ${database}`]);
        }
        assert.equal(armBudget.length, arms.length);
        const originalDigest = armBudget[0].sha256;
        assert.match(originalDigest, /^[a-f0-9]{64}$/);
        for (const { bytes, sha256: digest } of armBudget) {
            assert.equal(bytes, 65_403_881);
            assert.equal(digest, originalDigest);
        }
        checks.completed = true;
        return;

        const firstStart = observed.length;""")
first = source.index("        const firstStart = observed.length;")
last = source.index("    } catch (error) {\n        checks.completed = false;", first)
source = source[:first] + source[last:]
path.write_text(source)
