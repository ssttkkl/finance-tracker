"""Insert a diagnostic-only paired confirmation in the sealed benchmark controller."""
import sys
from pathlib import Path

path = Path(sys.argv[1])
source = path.read_text()


def replace(anchor, replacement):
    global source
    assert source.count(anchor) == 1, anchor
    source = source.replace(anchor, replacement)


replace("    const psqlArgs =", """    const journalCli = process.env.FT_CONFIRM_JOURNAL_CLI;
    const journalName = 'ft_confirm_client_journal_test';
    const journalDb = new URL(dbUrl);
    journalDb.pathname = '/' + journalName;
    let nextCli = null;
    let tracePath = null;
    assert.ok(journalCli);
    const psqlArgs =""")
replace("await measureCommand(ft,", "await measureCommand(nextCli ?? ft,")
replace("env: { ...cliEnv, FT_CLI_STATE_DIR: state, ...(flow ? {",
        "env: { ...cliEnv, FT_CLI_STATE_DIR: state, ...(tracePath && flow === 'confirm' ? { FT_CONFIRM_CLIENT_TRACE: tracePath } : {}), ...(flow ? {")
replace("        if (!legacyComparison) {\n            const [, controlCsv]", "        if (!journalCli && !legacyComparison) {\n            const [, controlCsv]")
replace("        const confirmation = {", """        const journalState = join(work, 'journal-state');
        await cp(primaryState, journalState, { recursive: true });
        // The reviewed SQLite state and both PostgreSQL databases share one synthetic session and origin.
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
        tool('psql', ['-XqAt', '-v', 'ON_ERROR_STOP=1', '--dbname', admin.href,
            '-c', `CREATE DATABASE ${journalName} TEMPLATE ${sourceName}`]);
        const armOrder = process.env.FT_CONFIRM_ARM_ORDER === 'journal-first'
            ? ['journal', 'reference'] : ['reference', 'journal'];
        const armBudget = [];
        for (const arm of armOrder) {
        const journal = arm === 'journal';
        const state = journal ? journalState : primaryState;
        const target = journal ? journalDb.href : dbUrl;
        psqlArgs[psqlArgs.length - 1] = target;
        nextCli = journal ? journalCli : null;
        tracePath = join(evidenceDir, `${arm}.phases.jsonl`);
        server = await startMeasured(productionEntry, [], { FT_DATABASE_URL: target });
        // Equal warm-up for each restarted backend. The commands only read the cloned session and workspace.
        for (let i = 0; i < 3; i++) await run(['account', 'list', ...scope], { state });
        observed.length = 0;
        const confirmation = {""")
replace("        checks.confirm = confirmation;", "        checks[`confirm_${arm}`] = confirmation;")
replace("confirm = await run(['import', 'confirm', batch, '--review', review.value.review_revision, ...scope]);",
        "confirm = await run(['import', 'confirm', batch, '--review', review.value.review_revision, ...scope], { state });")
replace("await record('large.confirm', confirm, {", "await record(`large.confirm.${arm}`, confirm, {")
replace("        const result = await run(['import', 'result', batch, ...scope]);",
        "        const result = await run(['import', 'result', batch, ...scope], { state });")
replace("        ])).value.page;\n        assert.equal(tail.nextAfter", "        ], { state })).value.page;\n        assert.equal(tail.nextAfter")
replace("        const batches = await run(['import', 'batches', ...scope]);",
        "        const batches = await run(['import', 'batches', ...scope], { state });")
replace("        const firstStart = observed.length;", """        armBudget.push({ arm, bytes: writes[0].bytes, sha256: writes[0].sha256,
            posted: serverFacts.posted, relations: serverFacts.exactPairs });
        await stopBackend();
        }
        assert.equal(armBudget[0].bytes, armBudget[1].bytes);
        assert.match(armBudget[0].sha256, /^[a-f0-9]{64}$/);
        assert.equal(armBudget[0].sha256, armBudget[1].sha256);
        evidence.armBudget = armBudget;
        checks.completed = true;
        return;

        const firstStart = observed.length;""")
# Remove the unrelated tail entirely, instead of allowing it to become unreachable source.
first = source.index("        const firstStart = observed.length;")
last = source.index("    } catch (error) {\n        checks.completed = false;", first)
source = source[:first] + source[last:]
path.write_text(source)
