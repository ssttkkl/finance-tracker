import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';

export const evidenceDigest = value => createHash('sha256').update(value).digest('hex');

const queryNames = ['workspace_id', 'base_ledger_seq', 'ledger_seq', 'epoch'];
const sequence = /^(0|[1-9][0-9]{0,18})$/;

export function readChangeCoordinates(url) {
    const query = url.searchParams;
    assert.equal(query.size, queryNames.length, 'Unexpected ledger changes query fields');
    assert.ok(queryNames.every(name => query.getAll(name).length === 1 && query.get(name)), 'Ambiguous ledger changes query');
    return changeCoordinates(query.get('workspace_id'), query.get('base_ledger_seq'), query.get('ledger_seq'), query.get('epoch'));
}

function changeCoordinates(workspace, base, target, epoch) {
    assert.equal(typeof workspace, 'string');
    assert.ok(workspace && typeof base === 'string' && sequence.test(base) &&
        typeof target === 'string' && sequence.test(target) && typeof epoch === 'string' && epoch.length > 0 && epoch.length <= 128,
    'Invalid ledger changes scope or version');
    return { workspaceHash: evidenceDigest(workspace), base, target, epochHash: evidenceDigest(epoch) };
}

function accountHash(account) {
    const { id, active, name, type, currencies, revision } = account;
    assert.equal(Object.keys(account).length, 6);
    assert.ok(typeof id === 'string' && sequence.test(id) && typeof revision === 'string' && sequence.test(revision));
    assert.ok(active === true && type === 'cash' && typeof name === 'string');
    assert.deepEqual(currencies, ['CNY']);
    return evidenceDigest(JSON.stringify([id, active, name, type, currencies, revision]));
}

export function readAccountPatch(body, request) {
    const { workspace_id, base_ledger_seq, ledger_seq, epoch, rules_version, changes } = JSON.parse(
        new TextDecoder('utf-8', { fatal: true }).decode(Buffer.from(body)),
    );
    assert.deepEqual(changeCoordinates(workspace_id, base_ledger_seq, ledger_seq, epoch), request);
    assert.ok(typeof rules_version === 'string' && rules_version.length > 0);
    assert.ok(Array.isArray(changes) && changes.length === 1, 'Expected one account patch');
    const [{ section, rows, deleted }] = changes;
    assert.equal(section, 'accounts');
    assert.deepEqual(deleted, []);
    assert.ok(Array.isArray(rows) && rows.length === 1, 'Expected one account row');
    const [{ position, value }] = rows;
    assert.ok(Number.isSafeInteger(position) && position >= 0);
    return { position, accountHash: accountHash(value), accountIdHash: evidenceDigest(value.id), rules: rules_version };
}

export function requireAccountPatch(requests, workspace, accountId) {
    const ledgerReads = requests.filter(row => ['snapshotPage', 'snapshot', 'changes'].includes(row.route));
    assert.equal(ledgerReads.length, 1, 'Expected one changes request and zero full snapshots');
    const [change] = ledgerReads;
    assert.equal(change.route, 'changes');
    assert.equal(change.status, 200);
    assert.equal(change.change.workspaceHash, evidenceDigest(workspace));
    assert.equal(change.change.base, '2');
    assert.equal(change.change.target, '3');
    assert.match(change.change.epochHash, /^[0-9a-f]{64}$/);
    assert.match(change.responseSha256, /^[0-9a-f]{64}$/);
    assert.equal(change.accountPatch.accountIdHash, evidenceDigest(accountId));
    return change;
}

export function proveAccountRefresh(requests, workspace, before, after, accountId) {
    assert.equal(before.seq, '2');
    assert.equal(after.seq, '3');
    assert.equal(before.epochHash, after.epochHash);
    assert.equal(before.rules, after.rules);
    assert.equal(before.category, after.category);
    assert.equal(before.otherSections, after.otherSections);
    const change = requireAccountPatch(requests, workspace, accountId);
    assert.equal(change.change.epochHash, before.epochHash);
    assert.equal(change.accountPatch.rules, after.rules);
    const position = change.accountPatch.position;
    assert.equal(accountHash(after.accounts[position]), change.accountPatch.accountHash);
    assert.ok(before.accounts.every(account => account.id !== accountId), 'Marker account already in v2');
    assert.deepEqual(after.accounts.filter((_, index) => index !== position), before.accounts);
    // The matching authenticated descriptors allow the checked target sections to witness the unchanged base.
    const authority = version => evidenceDigest(JSON.stringify([workspace, version.seq, version.epochHash,
        version.rules, version.category, version.accountTextHash, after.sectionHashes]));
    return { base: authority(before), target: authority(after), accountIdHash: change.accountPatch.accountIdHash };
}


export function matchingAccountRefresh(real, replay, identity) {
    const sha = /^[0-9a-f]{64}$/;
    if (!sha.test(identity?.v2?.authority) || !sha.test(identity?.v3?.authority) ||
        identity.v2.authority === identity.v3.authority || identity.v2.epochHash !== identity.v3.epochHash) return false;
    const expected = identity.refresh;
    if (!expected || expected.base !== identity.v2.authority || expected.target !== identity.v3.authority ||
        !sha.test(expected.firstPage) || !sha.test(expected.accountIdHash)) return false;
    const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);
    const changes = details => {
        if (!same(details?.checks?.refresh, expected)) return null;
        const reports = (details?.requestReports ?? []).filter(row => row.flow === 'refreshed-snapshot');
        if (reports.length !== 1) return null;
        const reads = reports[0].requests.filter(row => ['snapshotPage', 'snapshot', 'changes'].includes(row.route));
        if (reads.length !== 1) return null;
        const [row] = reads;
        if (row?.route !== 'changes' || row.status !== 200 || !sha.test(row.responseSha256) ||
            !same(row.change, { workspaceHash: identity.workspaceHash, base: '2', target: '3', epochHash: identity.v2.epochHash }) ||
            row.accountPatch?.accountIdHash !== expected.accountIdHash ||
            !sha.test(row.accountPatch.accountHash) ||
            !Number.isSafeInteger(row.accountPatch.position) || row.accountPatch.position < 0 ||
            typeof row.accountPatch.rules !== 'string' || row.accountPatch.rules.length === 0) return null;
        return row;
    };
    const a = changes(real);
    const b = changes(replay);
    return a !== null && b !== null && a.responseSha256 === b.responseSha256 &&
        a.responseDecodedBytes === b.responseDecodedBytes && same(a.accountPatch, b.accountPatch);
}
