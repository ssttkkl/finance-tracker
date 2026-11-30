"""Compare uninstrumented confirmation and reopen the original format with both packages."""
import sys
from pathlib import Path

path = Path(sys.argv[1])
source = path.read_text()


def replace(anchor, replacement):
    global source
    assert source.count(anchor) == 1, anchor
    source = source.replace(anchor, replacement)


replace("    const psqlArgs =", """    const candidateBackend = process.env.FT_CONFIRM_CANDIDATE_BACKEND;
    assert.ok(candidateBackend);
    let nextCli = null;
    const psqlArgs =""")
replace("await measureCommand(ft,", "await measureCommand(nextCli ?? ft,")

replace("        if (!legacyComparison) {\n            const [, controlCsv]", "        if (!candidateBackend && !legacyComparison) {\n            const [, controlCsv]")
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
            { name: 'baseline', cli: ft, entry: productionEntry, probe: false },
            { name: 'candidate', cli: ft, entry: candidateBackend, probe: false },
        ];
        const seedSha256 = await sha256(join(primaryState, 'client.sqlite'));
        const armBudget = [];
        evidence.armBudget = armBudget;
        for (const { name: arm, cli, entry, probe } of arms) {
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
        server = await startMeasured(entry, [], { FT_DATABASE_URL: target.href,
            JAVA_OPTS: '-Dft.test.confirmed-mirror-batch=true' });
        for (let i = 0; i < 3; i++) await run(['account', 'list', ...scope], { state, flow: null });

        observed.length = 0;
        const confirmation = {""")
replace("        checks.confirm = confirmation;", "        checks[`confirm_${arm}`] = confirmation;")
replace("confirm = await run(['import', 'confirm', batch, '--review', review.value.review_revision, ...scope]);",
        "confirm = await run(['import', 'confirm', batch, '--review', review.value.review_revision, ...scope], { state, flow: null });")

replace("await record('large.confirm', confirm, {", "await record(`large.confirm.${arm}`, confirm, {")
replace("        const result = await run(['import', 'result', batch, ...scope]);",
        "        const result = await run(['import', 'result', batch, ...scope], { state, flow: null });")
replace("        ])).value.page;\n        assert.equal(tail.nextAfter",
        "        ], { state, flow: null })).value.page;\n        assert.equal(tail.nextAfter")
replace("        const batches = await run(['import', 'batches', ...scope]);",
        "        const batches = await run(['import', 'batches', ...scope], { state, flow: null });")
replace("        const firstStart = observed.length;", """        const originalOutput = await readFile(confirm.stdoutPath);
        assert.deepEqual(await readFile(result.stdoutPath), originalOutput);
        proxy.closeAllConnections();
        await closeServer(proxy);
        const offline = await run(['import', 'result', batch, ...scope], { state, flow: null });
        assert.deepEqual(await readFile(offline.stdoutPath), originalOutput);
        const offlineResume = await run(['import', 'resume', batch, ...scope], { state, flow: null });
        assert.deepEqual(await readFile(offlineResume.stdoutPath), originalOutput);
        await listen(proxy, proxyPort);
        const submitReceived = writes[0].events.find(event => event.event === 'proxy_received_post');
        const submitAccepted = writes[0].events.find(event => event.event === 'proxy_reply_complete');
        const workerReceipt = confirmation.databaseDuring.find(sample => sample.originalReceipt?.id === receipt.receipt_id);
        assert.ok(submitReceived && submitAccepted);
        assert.equal(writes[0].encoding, 'identity');
        assert.equal(Number(writes[0].contentLength), writes[0].bytes);
        assert.ok(confirmation.databaseDuring.some(sample => sample.finished?.monotonicMs >= submitAccepted.monotonicMs &&
            sample.originalReceipt === null));
        assert.ok(workerReceipt, 'confirmation must wait for real PostgreSQL work');
        const status = await readFile('/proc/' + server.pid + '/status', 'utf8');
        const hwm = /^VmHWM:[ \\t]+(\\d+) kB$/m.exec(status);
        assert.ok(hwm, 'Ktor process peak could not be observed');
        armBudget.push({ arm, probe, backendPeakRssBytes: Number(hwm[1]) * 1024, bytes: writes[0].bytes, sha256: writes[0].sha256,
            contentLength: writes[0].contentLength, encoding: writes[0].encoding,
            posted: serverFacts.posted, relations: serverFacts.exactPairs, reviewStateSha256: seedSha256,
            afterSubmitTo202Ms: submitAccepted.monotonicMs - submitReceived.monotonicMs,
            after202ToOriginalReceiptObservedMs: workerReceipt.finished.monotonicMs - submitAccepted.monotonicMs,
            offlineArchiveReopened: true,
            outputSha256: createHash('sha256').update(originalOutput).digest('hex') });
        await stopBackend();
        tool('psql', ['-XqAt', '-v', 'ON_ERROR_STOP=1', '--dbname', admin.href, '-c', `DROP DATABASE ${database}`]);
        }
        assert.equal(armBudget.length, arms.length);
        const originalDigest = armBudget[0].sha256;
        const originalBytes = armBudget[0].bytes;
        assert.ok(originalBytes > 60_000_000);
        assert.match(originalDigest, /^[a-f0-9]{64}$/);
        for (const { bytes, sha256: digest } of armBudget) {
            assert.equal(bytes, originalBytes);
            assert.equal(digest, originalDigest);
        }
        checks.completed = true;
        return;

        const firstStart = observed.length;""")
first = source.index("        const firstStart = observed.length;")
last = source.index("    } catch (error) {\n        checks.completed = false;", first)
source = source[:first] + source[last:]
path.write_text(source)
