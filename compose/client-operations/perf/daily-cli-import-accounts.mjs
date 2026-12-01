import assert from 'node:assert/strict';

export const dailyImportAccountIds = ['import.account.create', 'import.account.currencies', 'import.account.undo',
    'import.cancel.keep-accounts', 'import.account.currencies.noop'];

export function buildDailyImportAccounts({ run, freshLedger, discardLedger, single, fixture }) {
    return Object.fromEntries(dailyImportAccountIds.map(id => {
        let ledger;
        let batch;
        let created;
        let before;
        const scoped = () => ['--revision', before.revision, ...ledger.scope];
        const name = 'Synthetic import account';
        const directory = () => run(['account', 'list', ...ledger.scope]);
        const batches = () => run(['import', 'batches', ...ledger.scope]);
        const create = () => ['import', 'account', 'create', batch.batch_id, '--name', name,
            '--type', 'cash', '--currency', 'CNY', ...scoped()];
        const idem = id.endsWith('.noop');
        const undo = id === 'import.account.undo';
        const keep = id === 'import.cancel.keep-accounts';
        return [id, {
            fixture,
            async setup() {
                ledger = await freshLedger();
                batch = await run(['import', 'prepare', single, ...ledger.scope]);
                assert.equal(batch.files[0].status, 'parsed');
                before = (await batches()).batches.find(item => item.batch_id === batch.batch_id);
                assert.equal(before.revision, batch.revision);
                if (id === 'import.account.create') return create();
                if (undo || keep) {
                    created = await run(create());
                    assert.ok(created.receipt.committed && created.account.account_id);
                    before = (await batches()).batches.find(item => item.batch_id === batch.batch_id);
                    if (keep) {
                        const use = await run(['cash', 'add', '--account', created.account.account_id, '--amount', '-7.60',
                            '--currency', 'CNY', '--type', 'consumption', '--occurred-at', '2026-12-15T12:34:00Z',
                            '--counterparty', 'Synthetic preserved purchase', ...ledger.scope]);
                        assert.ok(use.receipt.committed);
                        return ['import', 'cancel', batch.batch_id, ...scoped()];
                    }
                    return ['import', 'account', 'undo', batch.batch_id, ...scoped()];
                }
                return ['import', 'account', 'currencies', batch.batch_id, '--account', ledger.account.account_id,
                    '--account-revision', String(ledger.account.account_revision), '--currency', idem ? 'CNY' : 'CNY,USD', ...scoped()];
            },
            verify(value) {
                if (undo || keep) {
                    assert.equal(value.batch_id, batch.batch_id);
                    assert.deepEqual(value.account_changes, [{
                        operation_id: created.operation_id, account_id: created.account.account_id,
                        status: undo ? 'restored' : 'kept', code: null,
                    }]);
                    if (keep) assert.equal(value.cancelled, true);
                } else if (idem) {
                    assert.equal(value.changed, false);
                    assert.equal(value.account.account_id, ledger.account.account_id);
                    assert.equal(value.account.account_revision, ledger.account.account_revision);
                } else {
                    assert.ok(value.receipt.committed && value.account.account_id);
                    if (id === 'import.account.create') assert.equal(value.account.name, name);
                    else {
                        assert.equal(value.account.account_id, ledger.account.account_id);
                        assert.deepEqual(value.account.currencies, ['CNY', 'USD']);
                    }
                }
            },
            writes() {
                if (idem || keep) return [];
                if (undo) return ['PATCH', 'DELETE'].map(method => ({
                    method, path: '/api/v1/accounts/by-id/' + encodeURIComponent(created.account.account_id),
                }));
                return [{ method: 'POST', path: id === 'import.account.create' ? '/api/v1/accounts'
                    : '/api/v1/cash-import/accounts/currency-requirements' }];
            },
            async finish(value) {
                const entry = (await batches()).batches.find(item => item.batch_id === batch.batch_id);
                if (keep) assert.equal(entry, undefined);
                else {
                    assert.ok(entry);
                    if (idem) assert.equal(entry.revision, before.revision);
                }
                const accounts = (await directory()).accounts;
                if (undo) assert.ok(accounts.every(item => item.id !== created.account.account_id));
                else if (keep) {
                    assert.ok(accounts.some(item => item.id === created.account.account_id));
                    const rows = await run(['cash', 'list', '--keyword', 'Synthetic preserved purchase', ...ledger.scope]);
                    assert.equal(rows.page.items.length, 1);
                    assert.match(rows.page.items[0].amount, /^-7\.60*$/);
                } else {
                    assert.deepEqual(accounts.find(item => item.id === value.account.account_id).currencies, value.account.currencies);
                }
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
