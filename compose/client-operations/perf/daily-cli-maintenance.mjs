import assert from 'node:assert/strict';
import { join } from 'node:path';
import { writeFile } from 'node:fs/promises';

export const dailyMaintenanceIds = ['cash.edit', 'cash.plan', 'cash.commit', 'cash.candidates',
    'cash.delete', 'cash.delete.commit', 'cash.categorize'];

export function buildDailyCashMaintenance({ run, work, freshLedger, discardLedger, fixture }) {
    return Object.fromEntries(dailyMaintenanceIds.map(id => {
        let ledger;
        let before;
        let record;
        let plan;
        let category;
        const note = 'Synthetic checked maintenance';
        const list = () => run(['cash', 'list', '--start-index', '0', '--limit', '20', ...ledger.scope]);
        const preview = ['cash.edit', 'cash.plan', 'cash.commit'].includes(id);
        const deleting = id === 'cash.delete' || id === 'cash.delete.commit';
        return [id, {
            fixture,
            async setup() {
                ledger = await freshLedger();
                if (id === 'cash.categorize') {
                    const directory = await run(['category', 'list', ...ledger.scope]);
                    category = await run(['category', 'create', '--name', 'Synthetic daily household', '--revision',
                        String(directory.revision), ...ledger.scope]);
                }
                before = await list();
                assert.equal(before.page.total_count, 3000);
                const ids = before.page.items.slice(0, id === 'cash.categorize' ? 5 : 2).map(item => item.projection_id);
                const sequence = ['--ledger-seq', before.ledger_seq, ...ledger.scope];
                if (deleting) return ['cash', 'delete', ...ids, ...sequence, ...(id.endsWith('.commit') ? ['--confirm'] : [])];
                if (id === 'cash.categorize') return ['cash', 'categorize', ...ids, ...sequence, '--category', category.id];
                const anchor = before.page.items[0];
                if (id === 'cash.candidates') {
                    const target = before.page.items[1];
                    return ['cash', 'candidates', anchor.transaction_id, '--keyword', target.counterparty, ...ledger.scope];
                }
                assert.ok(preview);
                record = (await run(['cash', 'record', anchor.transaction_id, ...ledger.scope])).record;
                const path = join(work, 'maintenance-' + ledger.id + '.json');
                await writeFile(path, JSON.stringify({
                    intent: 'edit_entry', transaction_id: record.transaction_id, expected_revision: Number(record.row_revision),
                    entry_id: record.entry.entry_id, expected_entry_revision: Number(record.entry.revision), patch: { note },
                }), { flag: 'wx' });
                const args = ['cash', 'edit', '--input', path, ...ledger.scope];
                if (id === 'cash.edit') return args;
                plan = await run(args);
                assert.ok(plan.can_commit);
                if (id === 'cash.plan') return ['cash', 'plan', plan.plan_id, ...ledger.scope];
                return ['cash', 'commit', plan.plan_id, '--review', String(plan.plan_revision), ...ledger.scope];
            },
            verify(value) {
                if (deleting) {
                    assert.equal(value.projection_count, 2);
                    assert.equal(value.transaction_count, 2);
                    if (id.endsWith('.commit')) assert.equal(value.deleted, true);
                } else if (id === 'cash.categorize') {
                    assert.equal(value.projection_count, 5);
                    assert.equal(value.updated_transaction_count, 5);
                    assert.equal(value.category_id, category.id);
                } else if (id === 'cash.candidates') {
                    assert.ok(value.items.some(item => item.transaction_id === before.page.items[1].transaction_id));
                    assert.ok(value.items.every(item => item.transaction_id !== before.page.items[0].transaction_id));
                } else if (id === 'cash.edit') assert.ok(value.can_commit && value.plan_id);
                else if (id === 'cash.plan') assert.deepEqual(value, plan);
                else {
                    assert.ok(value.operation_id && value.receipt.committed && value.receipt.receipt_id);
                    assert.equal(value.receipt.plan_id, plan.plan_id);
                }
            },
            writes() {
                const routes = {
                    'cash.edit': ['POST', '/api/v1/cash-mutations/plans'],
                    'cash.delete': ['POST', '/api/v1/cash-projections/delete-impact'],
                    'cash.delete.commit': ['DELETE', '/api/v1/cash-projections'],
                    'cash.categorize': ['PUT', '/api/v1/cash-projections/categories'],
                };
                if (id === 'cash.commit') return [{ method: 'POST', path: '/api/v1/cash-mutations/plans/' +
                    encodeURIComponent(plan.plan_id) + '/commit' }];
                return routes[id] ? [{ method: routes[id][0], path: routes[id][1] }] : [];
            },
            async finish() {
                if (id === 'cash.delete.commit') {
                    const after = await list();
                    assert.equal(after.page.total_count, 2998);
                    assert.ok(after.page.items.every(item => before.page.items.slice(0, 2)
                        .every(removed => removed.projection_id !== item.projection_id)));
                } else if (id === 'cash.categorize') {
                    const after = await list();
                    assert.deepEqual(after.page.items.slice(0, 5).map(item => String(item.category.id)), Array(5).fill(category.id));
                    assert.equal(after.page.total_count, 3000);
                } else if (id === 'cash.commit') {
                    const current = (await run(['cash', 'record', record.transaction_id, ...ledger.scope])).record;
                    const changed = (await list()).page.items.find(item => item.transaction_id === record.transaction_id);
                    assert.equal(changed?.note, note);
                    assert.deepEqual(current.fields.amount, record.fields.amount);
                } else {
                    const after = await list();
                    assert.equal(after.ledger_seq, before.ledger_seq);
                    assert.deepEqual(after.page, before.page);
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
