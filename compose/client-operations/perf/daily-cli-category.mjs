import assert from 'node:assert/strict';

export const dailyCategoryIds = ['category.create', 'category.edit', 'category.reorder', 'category.impact', 'category.delete'];

export function buildDailyCategoryScenarios({ run, freshLedger, discardLedger, fixture }) {
    return Object.fromEntries(dailyCategoryIds.map(id => {
        let ledger;
        let parent;
        let target;
        let sibling;
        let previous;
        let impact;
        const list = () => run(['category', 'list', ...ledger.scope]);
        const categoryPath = () => '/api/v1/cash-categories/' + encodeURIComponent(target.id);
        async function create(name, parent, description) {
            const directory = await list();
            return run(['category', 'create', '--name', name, '--revision', String(directory.revision),
                ...(parent ? ['--parent', parent.id] : []), ...(description ? ['--description', description] : []), ...ledger.scope]);
        }
        const edits = id === 'category.edit';
        const reorders = id === 'category.reorder';
        return [id, {
            fixture,
            async setup() {
                ledger = await freshLedger();
                parent = await create('Daily expense group');
                if (id === 'category.create') {
                    previous = await list();
                    return ['category', 'create', '--name', 'Daily essentials', '--parent', parent.id,
                        '--revision', String(previous.revision), ...ledger.scope];
                }
                if (reorders) sibling = await create('Daily other', parent);
                target = await create('Daily essentials', parent, 'Original description');
                previous = await list();
                if (edits) return ['category', 'edit', target.id, '--name', 'Daily household', '--root', '--clear-description',
                    '--revision', String(previous.revision), ...ledger.scope];
                if (reorders) return ['category', 'reorder', target.id, '--direction', 'before_target', '--target', sibling.id,
                    '--revision', String(previous.revision), ...ledger.scope];
                if (id === 'category.impact') {
                    const sample = await run(['cash', 'list', '--limit', '1', ...ledger.scope]);
                    await run(['cash', 'categorize', sample.page.items[0].projection_id, '--ledger-seq', sample.ledger_seq,
                        '--category', target.id, ...ledger.scope]);
                    return ['category', 'impact', target.id, ...ledger.scope];
                }
                impact = await run(['category', 'impact', target.id, ...ledger.scope]);
                assert.equal(impact.direct_usage_count, 0);
                return ['category', 'delete', target.id, '--confirm', '--revision', String(impact.revision),
                    '--category-revision', String(impact.category_revision), '--usage', '0', ...ledger.scope];
            },
            verify(value) {
                if (id === 'category.impact') {
                    assert.equal(value.category_id, target.id);
                    assert.equal(value.direct_usage_count, 1);
                    assert.equal(value.child_count, 0);
                } else if (id === 'category.delete') {
                    assert.equal(value.category_id, target.id);
                    assert.equal(value.cleared_transaction_count, 0);
                    assert.ok(value.revision > impact.revision);
                } else if (edits) {
                    assert.equal(value.id, target.id);
                    assert.equal(value.parent_id, null);
                    assert.ok(value.description === '' || value.description === null);
                    assert.deepEqual(value.path, ['Daily household']);
                } else {
                    assert.equal(value.parent_id, parent.id);
                    assert.deepEqual(value.path, ['Daily expense group', 'Daily essentials']);
                    if (reorders) assert.ok(value.sort_order < sibling.sort_order + 1);
                }
            },
            writes() {
                if (id === 'category.impact') return [];
                if (id === 'category.create') return [{ method: 'POST', path: '/api/v1/cash-categories' }];
                return [{ method: edits ? 'PATCH' : reorders ? 'POST' : 'DELETE',
                    path: categoryPath() + (reorders ? '/reorder' : '') }];
            },
            async finish(value) {
                const after = await list();
                if (id === 'category.impact') assert.ok(after.items.some(item => item.id === target.id));
                else if (id === 'category.delete') assert.ok(after.items.every(item => item.id !== target.id));
                else {
                    assert.deepEqual(after.items.find(item => item.id === value.id), value);
                    if (reorders) assert.ok(after.items.findIndex(item => item.id === target.id) <
                        after.items.findIndex(item => item.id === sibling.id));
                }
                assert.ok(after.items.some(item => item.id === parent.id && item.name === parent.name));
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
