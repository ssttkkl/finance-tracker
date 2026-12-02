import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFile, writeFile } from 'node:fs/promises';
import { basename, join } from 'node:path';

export const adjustedReviewId = 'import.review.multi-adjusted';

export async function dailySourceFiles(directory) {
    assert.ok(directory, 'expected an explicitly generated 3-source fixture directory');
    const manifest = JSON.parse(await readFile(join(directory, 'manifest.json'), 'utf8'));
    assert.deepEqual(manifest.files.map(file => file.source), ['alipay', 'wechat', 'ccb_debit']);
    assert.deepEqual(manifest.files.map(file => file.rows), [450, 450, 100]);
    return Promise.all(manifest.files.map(async ({ file, sha256 }) => {
        assert.equal(basename(file), file);
        const path = join(directory, file);
        assert.equal(createHash('sha256').update(await readFile(path)).digest('hex'), sha256);
        return path;
    }));
}

export async function buildDailyAdjustedReview({ run, work, scope, account, review, fixture, directory }) {
    const files = await dailySourceFiles(directory);
    const digest = createHash('sha256').update(fixture);
    for (const file of files) digest.update(await readFile(file));
    let batch;
    let initial;
    let chosen;
    let alternate;
    const refs = item => item.member_refs.map(member => member.row_ref).filter(Boolean).sort();
    return {
        fixture: digest.digest('hex'),
        async setup() {
            batch = await run(['import', 'prepare', ...files, ...scope]);
            assert.ok(batch.files.every(file => file.status === 'parsed'));
            initial = await review(batch);
            assert.equal(initial.summary.create_posted, 1000);
            assert.equal(initial.summary.relations_accepted, 2);
            assert.equal(initial.summary.relations_deferred, 1);
            const pending = await run(['import', 'items', batch.batch_id, '--status', 'pending', '--limit', '20', ...scope]);
            const details = await Promise.all(pending.items.map(item => run(
                ['import', 'item', batch.batch_id, '--id', item.preview_item_id, ...scope])));
            const choice = details.flatMap(detail => detail.relation_choices).find(item => item.candidates.length === 2);
            assert.ok(choice);
            const alipay = batch.files.find(file => file.name === 'alipay.csv');
            const ccb = batch.files.find(file => file.name === 'ccb.xls');
            chosen = [ccb.ref + ':r105', alipay.ref + ':r15'].sort();
            alternate = alipay.ref + ':r457';
            const candidate = choice.candidates.find(value => JSON.stringify(refs(value)) === JSON.stringify(chosen));
            assert.ok(candidate);
            assert.ok(choice.candidates.some(value => refs(value).includes(alternate)));
            assert.ok(choice.candidates.every(value => value.display.amount === '-4.07' && value.display.currency === 'CNY'));
            const path = join(work, 'adjust-' + batch.batch_id + '.json');
            await writeFile(path, JSON.stringify({
                expected_session_revision: Number(initial.session_revision),
                previous_plan_id: initial.plan_id,
                account_selections: batch.source_accounts.map(group => ({
                    source_account_ref: group.source_account_ref, account_id: account.account_id,
                    expected_account_revision: Number(account.account_revision),
                })),
                row_choices: [], relation_choices: [{ suggestion_id: choice.suggestion_id, action: 'accept',
                    candidate_id: candidate.candidate_id }], entry_choices: [],
            }));
            return ['import', 'review', batch.batch_id, '--choices', path, ...scope];
        },
        verify(value) {
            assert.equal(value.session_id, initial.session_id);
            assert.equal(value.ledger_seq, initial.ledger_seq);
            assert.notEqual(value.review_revision, initial.review_revision);
            assert.equal(value.summary.create_posted, 1000);
            assert.equal(value.summary.relations_accepted, 3);
            assert.equal(value.summary.relations_deferred, 0);
        },
        async finish(value) {
            const matching = [];
            let cursor;
            do {
                const response = await run(['import', 'items', batch.batch_id, '--limit', '200',
                    ...(cursor ? ['--cursor', cursor] : []), ...scope]);
                matching.push(...response.items.filter(item => refs(item).some(ref => [...chosen, alternate].includes(ref))));
                cursor = response.next_cursor;
            } while (cursor);
            assert.equal(matching.length, 2);
            const expected = new Set([JSON.stringify(chosen), JSON.stringify([alternate])]);
            for (const item of matching) {
                assert.equal(item.confirmation_status, 'confirmed');
                assert.equal(item.display.currency, 'CNY');
                assert.equal(item.display.amount, '-4.07');
                assert.ok(expected.delete(JSON.stringify(refs(item))));
                const detail = await run(['import', 'item', batch.batch_id, '--id', item.preview_item_id, ...scope]);
                assert.deepEqual(detail.members.map(member => member.row_ref).sort(), refs(item));
            }
            assert.equal(expected.size, 0);
            const cancelled = await run(['import', 'cancel', batch.batch_id, '--revision', String(value.session_revision), ...scope]);
            assert.equal(cancelled.cancelled, true);
        },
    };
}
