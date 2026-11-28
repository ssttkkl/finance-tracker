import assert from 'node:assert/strict';
import { cashListFixture } from './cash-list-cache-fixture.mjs';

const targetSnapshotBytes = 60_298_200;
export const scaleCounts = { transactions: 12724, entries: 9729, bindings: 38558, relations: 2995, transfers: 17 };

export function cashListScaleFixture(counts = scaleCounts, encodedTarget = targetSnapshotBytes) {
    const template = cashListFixture();
    const facts = template.facts;
    const [transaction] = facts.cash_transactions;
    const [component] = facts.cash_transaction_components;
    const [entry] = facts.cash_entries;
    const [member] = facts.cash_entry_members;
    const [binding] = facts.cash_source_bindings;
    const start = BigInt(transaction.id);
    const transactionId = index => String(start + BigInt(index));
    const componentId = index => String(7001 + index);
    const entryId = index => 'scale-entry-' + String(index).padStart(5, '0');
    const id = index => 'scope-category-' + index;
    const pairCount = counts.relations * 2;
    const { created_at } = transaction;
    const coverages = Array.from({ length: 4 }, (_, group) => ({
        evidence: 'synthetic-coverage-witness-' + group,
        query: 'statements downloaded from the synthetic fixture'.repeat(4),
        page_proof: (String.fromCharCode(97 + group) + '0123456789ab').repeat(21),
        complete: true,
    }));
    facts.accounts = [
        { ...facts.accounts[0], currencies: ['CNY', 'USD'] },
        { ...facts.accounts[0], id: '20', name: 'Synthetic savings' },
    ];
    facts.cash_categories = Array.from({ length: 6 }, (_, index) => ({
        id: id(index), parent_id: index === 0 ? null : id(0),
        parent_scope_key: index === 0 ? '' : id(0),
        name: index === 0 ? 'Synthetic categories' : 'Synthetic category ' + index,
        normalized_name: index === 0 ? 'synthetic categories' : 'synthetic category ' + index,
        description: null, category_path: index === 0 ? 'Synthetic categories' : 'Synthetic categories / Synthetic category ' + index,
        depth: index === 0 ? 0 : 1, sort_order: String(index), revision: '1', created_at, updated_at: created_at,
    }));
    facts.category_directory_revision = '1';
    for (const collection of ['cash_transactions', 'cash_transaction_components', 'cash_entries',
        'cash_entry_members', 'cash_source_bindings', 'transaction_relations']) facts[collection] = [];

    let bindingId = 0;
    for (let index = 0; index < counts.transactions; index++) {
        const root = index < pairCount ? index - index % 2 : index;
        const group = Math.floor(root / 2);
        const primary = index === root;
        const transfer = index < pairCount && group % 173 === 0 && group / 173 < counts.transfers;
        const date = new Date(Date.UTC(2026, 5 + root % 5, 1 + Math.floor(root / 5) % 27,
            3 + root % 10, (root * 11) % 58 + (primary ? 0 : 1))).toISOString();
        const amount = index >= pairCount ? (index % 11 === 0 ? '34.99' : '-12.340000000000000001')
            : (primary ? '-100' : transfer ? '100' : '20');
        const kind = index >= pairCount ? (amount.startsWith('-') ? 'consumption' : 'income')
            : transfer ? (primary ? 'transfer_out' : 'transfer_in') : (primary ? 'consumption' : 'refund');
        const currency = index >= counts.transactions - 5 ? 'USD' : 'CNY';
        const accountId = transfer && !primary ? '20' : '10';
        const categoryId = index % 8 === 0 && !transfer ? id(1 + root % 5) : null;
        const counterparty = 'Synthetic ' + (root % 3 === 0 ? 'orchard ' : 'merchant ') + (root % 53);
        const note = 'Synthetic annotation ' + (root % 73);
        facts.cash_transactions.push({
            ...transaction, id: transactionId(index), account_id: accountId, occurred_at: date, created_at: date,
            amount, currency, counterparty, note, category_id: categoryId, record_id: 'synthetic-record-' + index,
            record_type: kind, record_subtype: transfer ? 'ordinary_transfer' : 'not_applicable',
            source_type: index % 2 ? 'alipay' : 'ccb_debit', source_payload: { witness: '' },
        });
        facts.cash_transaction_components.push({ ...component, id: componentId(index), cash_transaction_id: transactionId(index),
            account_id: accountId, amount, currency, created_at: date });
        if (primary) {
            facts.cash_entries.push({ ...entry, id: entryId(root), root_transaction_id: transactionId(root),
                identity_transaction_id: transactionId(root), category_id: categoryId, counterparty, note });
        }
        facts.cash_entry_members.push({ ...member, transaction_id: transactionId(index), entry_id: entryId(root) });
        const extra = index < counts.bindings - 3 * counts.transactions ? 1 : 0;
        for (let part = 0; part < 3 + extra; part++) {
            facts.cash_source_bindings.push({
                ...binding, id: String(++bindingId), transaction_id: transactionId(index),
                source_type: index % 2 ? 'alipay' : 'ccb_debit',
                source_scope_kind: part === 0 ? 'account' : 'file_local',
                source_scope_key: 'synthetic-scope-' + part + '-' + root % 39,
                identity_kind: part === 0 ? 'provider_id' : 'file_occurrence',
                identity_key: 'synthetic-source-' + index + '-' + part,
                identity_strength: part === 0 ? 'provider' : 'file_local',
                coverage: coverages[(root + part) % 4], created_at: date, updated_at: date,
            });
        }
        if (primary && root < pairCount) facts.transaction_relations.push({
            id: String(group + 1), kind: transfer ? 'transfer_pair' : 'refund_offset',
            primary_transaction_id: transactionId(root), secondary_transaction_id: transactionId(root + 1),
            primary_component_id: componentId(root), secondary_component_id: componentId(root + 1),
            anchor_transaction_id: transactionId(root), anchor_component_id: componentId(root),
            primary_role: transfer ? 'outgoing' : 'expense', secondary_role: transfer ? 'incoming' : 'refund',
            state: 'confirmed', active: true, row_revision: '1', decision_group_id: null, decision_source: 'system',
            evidence: { fixture: 'synthetic accepted relation' }, applied_amount: transfer ? '0' : '20',
            rule_id: 'fixture', created_by: 'fixture', created_at: date, decided_by: 'fixture', decided_at: date, decision_reason: '',
        });
    }
    assert.equal(facts.cash_entries.length, counts.entries);
    assert.equal(facts.cash_source_bindings.length, counts.bindings);
    assert.equal(facts.transaction_relations.length, counts.relations);
    assert.equal(facts.transaction_relations.filter(item => item.kind === 'transfer_pair').length, counts.transfers);
    if (encodedTarget === null) return template;
    const remaining = encodedTarget - Buffer.byteLength(JSON.stringify(template));
    assert(remaining > 0, 'Synthetic fact structure exceeded its calibrated body size');
    const width = Math.floor(remaining / facts.cash_transactions.length);
    const extra = remaining % facts.cash_transactions.length;
    for (const [index, fact] of facts.cash_transactions.entries()) {
        const marker = 'synthetic-source-payload-' + index + '-';
        const size = width + (index < extra ? 1 : 0);
        fact.source_payload.witness = marker.repeat(Math.ceil(size / marker.length)).slice(0, size);
    }
    return template;
}
