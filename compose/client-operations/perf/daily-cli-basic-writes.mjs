import assert from 'node:assert/strict';

export const dailyBasicWriteIds = ['account.create', 'cash.add', 'cash.transfer'];

export function buildDailyBasicWrites({ run, freshLedger, discardLedger, fixture }) {
    return Object.fromEntries(dailyBasicWriteIds.map(id => {
        let ledger;
        let reserve;
        let beforeTransfer;
        const name = 'Synthetic daily reserve';
        const counterparty = 'Synthetic daily marker';
        const receipt = value => {
            assert.ok(value.operation_id);
            assert.ok(value.receipt.receipt_id && value.receipt.committed);
        };
        return [id, {
            fixture,
            async setup() {
                ledger = await freshLedger();
                if (id === 'account.create')
                    return ['account', 'create', '--name', name, '--type', 'cash', '--currency', 'CNY,USD', ...ledger.scope];
                if (id === 'cash.add')
                    return ['cash', 'add', '--account', ledger.account.account_id, '--amount', '-9.87', '--currency', 'CNY',
                        '--type', 'consumption', '--occurred-at', '2026-12-15T12:34:00+00:00', '--counterparty', counterparty, ...ledger.scope];
                reserve = (await run(['account', 'create', '--name', name, '--type', 'cash', '--currency', 'USD', ...ledger.scope])).account;
                beforeTransfer = await run(['cash', 'summary', ...ledger.scope]);
                return ['cash', 'transfer', '--from-account', ledger.account.account_id, '--to-account', reserve.account_id,
                    '--amount', '12.50', '--from-currency', 'CNY', '--to-currency', 'USD', '--to-amount', '1.75',
                    '--date', '2026-12-15', '--time', '12:34', '--note', counterparty, ...ledger.scope];
            },
            verify: receipt,
            writes: () => [{ method: 'POST', path: id === 'account.create' ? '/api/v1/accounts'
                : id === 'cash.add' ? '/api/v1/cash-records/commands' : '/api/v1/cashflow/transfer/commands' }],
            async finish(value) {
                if (id === 'account.create') {
                    assert.equal(value.account.name, name);
                    assert.deepEqual(value.account.currencies, ['CNY', 'USD']);
                    const directory = await run(['account', 'list', ...ledger.scope]);
                    assert.equal(directory.accounts.filter(item => item.name === name && item.id === value.account.account_id).length, 1);
                    return;
                }
                if (id === 'cash.add') {
                    const rows = await run(['cash', 'list', '--keyword', counterparty, ...ledger.scope]);
                    assert.equal(rows.page.items.length, 1);
                    assert.equal(rows.page.items[0].currency, 'CNY');
                    assert.match(rows.page.items[0].amount, /^-9\.87(?:0+)?$/);
                } else {
                    const page = await run(['cash', 'list', '--type', 'internal_transfer', '--hide-zero-amount', 'false', ...ledger.scope]);
                    const transfers = page.page.items.filter(item => item.transfer != null);
                    const [item] = transfers;
                    assert.equal(transfers.length, 1);
                    assert.equal(String(item.transfer.from_account.id), ledger.account.account_id);
                    assert.equal(String(item.transfer.to_account.id), reserve.account_id);
                    assert.equal(item.transfer.from_currency, 'CNY');
                    assert.equal(item.transfer.to_currency, 'USD');
                    assert.match(item.transfer.from_amount, /^-?12\.5(?:0+)?$/);
                    assert.match(item.transfer.to_amount, /^1\.75(?:0+)?$/);
                    const after = await run(['cash', 'summary', ...ledger.scope]);
                    assert.deepEqual(after.months, beforeTransfer.months);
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
