import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { join } from 'node:path';

export const dailyRecoveryIds = ['cash.pending', 'cash.resume', 'cash.list.refresh'];

export function buildDailyRecoveryScenarios({ run, work, freshLedger, discardLedger, fixture, dropCashResponse, password, email }) {
    return Object.fromEntries(dailyRecoveryIds.map(id => {
        let ledger;
        let pending;
        let reference;
        let newAccount;
        const note = 'Synthetic response-loss marker';
        const list = () => ['cash', 'list', '--limit', '20', ...ledger.scope];
        return [id, {
            fixture,
            async setup() {
                ledger = await freshLedger();
                if (id === 'cash.list.refresh') {
                    const previous = await run(list());
                    assert.equal(previous.ledger_seq, ledger.baseline.ledger_seq);
                    const state = join(work, 'cash-secondary-' + randomBytes(8).toString('hex'));
                    await run(['auth', 'login', '--email', email, '--password-stdin'], { stdin: password, state });
                    const session = await run(['workspace', 'use', ledger.id], { state });
                    assert.equal(session.active_workspace_id, ledger.id);
                    newAccount = (await run(['account', 'create', '--name', 'Synthetic new savings account', '--type', 'cash',
                        '--currency', 'CNY', ...ledger.scope], { state })).account;
                    reference = await run(list(), { state });
                    assert.notEqual(reference.ledger_seq, previous.ledger_seq);
                    return list();
                }
                await dropCashResponse(() => run(['cash', 'add', '--account', ledger.account.account_id,
                    '--amount', '-9.43', '--currency', 'CNY', '--type', 'consumption',
                    '--occurred-at', '2026-12-15T12:34:00+00:00', '--counterparty', note, ...ledger.scope],
                { expectedError: 'result_unknown' }));
                const observed = await run(['cash', 'pending', ...ledger.scope]);
                assert.equal(observed.operations.length, 1);
                [pending] = observed.operations;
                assert.equal(pending.kind, 'cash_create_manual');
                return id === 'cash.pending' ? ['cash', 'pending', ...ledger.scope]
                    : ['cash', 'resume', pending.id, ...ledger.scope];
            },
            verify(value) {
                if (id === 'cash.pending') assert.deepEqual(value.operations, [pending]);
                else if (id === 'cash.resume') {
                    assert.equal(value.operation_id, pending.id);
                    assert.ok(value.receipt.receipt_id && value.receipt.committed);
                } else {
                    assert.equal(value.ledger_seq, reference.ledger_seq);
                    assert.deepEqual(value.page, reference.page);
                }
            },
            allowNoRequests: id === 'cash.pending',
            verifyRequests(requests) {
                if (id === 'cash.list.refresh') {
                    assert.equal(requests.filter(request => request.path === '/api/v1/ledger/changes').length, 1);
                    assert.equal(requests.filter(request => request.path.startsWith('/api/v1/ledger/snapshot')).length, 0);
                } else if (id === 'cash.resume') {
                    assert.equal(requests.filter(request => request.path === '/api/v1/cash-mutations/receipts/by-key').length, 1);
                }
            },
            async finish(value) {
                if (id === 'cash.list.refresh') {
                    const directory = await run(['account', 'list', ...ledger.scope]);
                    assert.ok(directory.accounts.some(account => account.id === newAccount.account_id));
                    return;
                }
                if (id === 'cash.resume') {
                    const replay = await run(['cash', 'resume', pending.id, ...ledger.scope]);
                    assert.deepEqual(replay.receipt, value.receipt);
                    assert.deepEqual((await run(['cash', 'pending', ...ledger.scope])).operations, []);
                }
                const rows = await run(['cash', 'list', '--keyword', note, ...ledger.scope]);
                assert.equal(rows.page.items.length, 1);
                assert.match(rows.page.items[0].amount, /^-9\.43(?:0+)?$/);
                assert.equal(rows.page.items[0].currency, 'CNY');
            },
            async cleanup() {
                if (ledger) {
                    await discardLedger(ledger);
                    ledger = undefined;
                }
            },
        }];
    }));
}
