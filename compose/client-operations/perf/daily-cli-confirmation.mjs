import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { setTimeout as delay } from 'node:timers/promises';
import { promisify } from 'node:util';
import { sampleConfirmDatabase } from './large-support.mjs';
import { holdCashWriteLock, waitForCashWriter } from './postgres-lock.mjs';

const exec = promisify(execFile);
export const dailyConfirmationIds = ['import.confirm.no-wait', 'import.status', 'import.cancel-confirmation'];

export function buildDailyConfirmations({ digest, draft, review, run, scope, postgres, ledgerSeq, email }) {
    assert.ok(postgres, 'real PostgreSQL is required for background confirmation controls');
    const psqlArgs = ['-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '--dbname', postgres];
    const psql = async args => (await exec('psql', [...psqlArgs, ...args])).stdout.trim();
    return Object.fromEntries(dailyConfirmationIds.map(id => {
        let lock;
        let key;
        const accept = id === 'import.confirm.no-wait';
        const cancel = id === 'import.cancel-confirmation';
        const statusArgs = () => ['import', 'status', key, ...scope];
        const cancelArgs = () => ['import', 'cancel-confirmation', key, ...scope];
        const verifyStatus = (value, statuses) => {
            assert.equal(value.operation_id, key);
            assert.ok(statuses.includes(value.status));
            assert.equal(value.receipt_id, null);
        };
        const release = async () => {
            const held = lock;
            lock = null;
            await held?.release();
        };
        const scenario = {
            fixture: digest,
            async setup() {
                const batch = await draft();
                const plan = await review(batch);
                key = batch.batch_id;
                const args = ['import', 'confirm', key, '--review', plan.review_revision, '--no-wait', ...scope];
                lock = await holdCashWriteLock(psqlArgs);
                if (accept) return args;
                verifyStatus(await run(args), ['accepted', 'running']);
                await waitForCashWriter(psql, lock.pid);
                return cancel ? cancelArgs() : statusArgs();
            },
            verify(value) {
                verifyStatus(value, accept ? ['accepted', 'running'] : cancel ? ['cancel_requested'] : ['running']);
            },
            writes: () => accept ? [{ method: 'POST', path: '/api/v1/cash-import/write-set' }]
                : cancel ? [{ method: 'POST', path: '/api/v1/cash-import/write-set/cancel' }] : [],
            async finish() {
                if (accept) await waitForCashWriter(psql, lock.pid);
                if (!cancel) verifyStatus(await run(cancelArgs()), ['cancel_requested']);
                await release();
                const deadline = performance.now() + 30_000;
                let state;
                do {
                    state = await run(statusArgs());
                    verifyStatus(state, ['cancel_requested', 'cancelled']);
                    if (state.status === 'cancelled') break;
                    await delay(200);
                } while (performance.now() < deadline);
                assert.equal(state.status, 'cancelled');
                const ledger = await run(['cash', 'list', '--limit', '1', ...scope]);
                assert.equal(ledger.ledger_seq, ledgerSeq);
                const database = await sampleConfirmDatabase(psqlArgs, scope[1], email, key);
                assert.equal(database.originalReceipt, null);
                assert.equal(database.ledgerSeq, ledgerSeq);
            },
            cleanup: release,
        };
        return [id, scenario];
    }));
}
