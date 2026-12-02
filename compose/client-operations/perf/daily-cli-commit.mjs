import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFile } from 'node:fs/promises';

export const dailyCommitIds = ['import.confirm.single', 'import.confirm.multi', 'import.result', 'import.resume', 'import.confirm.rebase'];

export async function buildDailyCommits({ run, freshLedger, discardLedger, sourceFiles, reviewArgs, fixture, skipImportPost, importKeys }) {
    return Object.fromEntries(await Promise.all(dailyCommitIds.map(async id => {
        const multi = id === 'import.confirm.multi';
        const rebase = id === 'import.confirm.rebase';
        const direct = id.startsWith('import.confirm.') && !rebase;
        const count = multi ? 1000 : 300;
        const files = multi ? sourceFiles.multi : sourceFiles.single;
        const digest = createHash('sha256').update(fixture);
        for (const file of files ?? []) digest.update(await readFile(file));
        const fullFixture = digest.digest('hex');
        let ledger;
        let batch;
        let original;
        let originalAttempt;
        const verifyReceipt = value => {
            assert.equal(value.batch_id, batch.batch_id);
            assert.ok(value.items_complete && value.receipt.committed && value.receipt.receipt_id);
            assert.equal(value.receipt.summary.created_posted, count);
            assert.notEqual(value.receipt.ledger_seq, ledger.baseline.ledger_seq);
        };
        return [id, {
            fixture: fullFixture,
            async setup() {
                assert.ok(files);
                ledger = await freshLedger();
                batch = await run(['import', 'prepare', ...files, ...ledger.scope]);
                assert.equal(batch.files.length, files.length);
                assert.ok(batch.files.every(file => file.status === 'parsed'));
                const plan = await run(await reviewArgs(batch, ledger.scope, ledger.account));
                assert.equal(plan.summary.create_posted, count);
                assert.equal(plan.summary.relations_accepted, multi ? 2 : 0);
                const command = ['import', 'confirm', batch.batch_id, '--review', plan.review_revision, ...ledger.scope];
                if (direct) return command;
                if (rebase) {
                    await skipImportPost(() => run([...command, '--no-wait'], { expectedError: 'result_unknown' }));
                    const changed = await run(['account', 'create', '--name', 'Synthetic unrelated account', '--type',
                        'cash', '--currency', 'CNY', ...ledger.scope]);
                    assert.ok(changed.receipt.committed);
                    originalAttempt = importKeys.length;
                    return ['import', 'resume', batch.batch_id, ...ledger.scope];
                }
                if (id === 'import.result') {
                    original = await run(command);
                    verifyReceipt(original);
                    return ['import', 'result', batch.batch_id, '--offset', '0', '--limit', '20', ...ledger.scope];
                }
                const accepted = await run([...command, '--no-wait']);
                assert.ok(['accepted', 'running'].includes(accepted.status));
                assert.equal(accepted.operation_id, batch.batch_id);
                return ['import', 'resume', batch.batch_id, ...ledger.scope];
            },
            verify(value) {
                if (id === 'import.result') assert.deepEqual(value.receipt, original.receipt);
                else verifyReceipt(value);
            },
            writes: () => Array.from({ length: rebase ? 2 : direct ? 1 : 0 }, () =>
                ({ method: 'POST', path: '/api/v1/cash-import/write-set' })),
            async finish(value) {
                if (rebase) assert.deepEqual(importKeys.slice(originalAttempt), [batch.batch_id, batch.batch_id + ':attempt:1']);
                const reopened = await run(['import', 'result', batch.batch_id, ...ledger.scope]);
                assert.deepEqual(reopened.receipt, value.receipt);
                if (multi) {
                    const projections = await run(['cash', 'list', '--composition', 'payment_mirror', ...ledger.scope]);
                    assert.equal(projections.page.items.length, 2);
                    assert.deepEqual(projections.page.items.map(item => item.currency), ['CNY', 'CNY']);
                    assert.deepEqual(projections.page.items.map(item => item.amount.replace(/(\.\d{2})0+$/, '$1')).sort(),
                        ['-4.05', '-4.06']);
                }
            },
            async cleanup() {
                if (ledger) {
                    await discardLedger(ledger);
                    ledger = undefined;
                }
            },
        }];
    })));
}
