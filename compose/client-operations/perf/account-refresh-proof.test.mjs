import assert from 'node:assert/strict';
import test from 'node:test';
import { evidenceDigest, matchingAccountRefresh, proveAccountRefresh, readAccountPatch, readChangeCoordinates } from './account-refresh-proof.mjs';

const workspace = 'test-workspace';
const epoch = 'epoch-1';
const url = new URL('http://localhost/ledger/changes?workspace_id=test-workspace&base_ledger_seq=2&ledger_seq=3&epoch=epoch-1');
const coordinates = readChangeCoordinates(url);
const account = { id: '2', active: true, name: 'Marker', type: 'cash', currencies: ['CNY'], revision: '1' };
const body = { workspace_id: workspace, base_ledger_seq: '2', ledger_seq: '3', epoch, rules_version: '1',
    changes: [{ section: 'accounts', rows: [{ position: 1, value: account }], deleted: [] }] };
const before = { seq: '2', epochHash: evidenceDigest(epoch), rules: '1', category: '1', otherSections: evidenceDigest('other'),
    accountTextHash: evidenceDigest('base'), accounts: [{ ...account, id: '1' }] };
const after = { ...before, seq: '3', accountTextHash: evidenceDigest('target'), sectionHashes: [['cash_transactions', evidenceDigest('cash')]], accounts: [...before.accounts, account] };
const request = { route: 'changes', status: 200, change: coordinates,
    responseSha256: evidenceDigest(JSON.stringify(body)), responseDecodedBytes: Buffer.byteLength(JSON.stringify(body)),
    accountPatch: readAccountPatch(JSON.stringify(body), coordinates) };

test('account refresh proves one actual addition at its declared position', () => {
    const proof = proveAccountRefresh([request], workspace, before, after, account.id);
    assert.notEqual(proof.target, proof.base);
    assert.throws(() => proveAccountRefresh([request], workspace, before, { ...after, accounts: before.accounts }, account.id));
    assert.throws(() => proveAccountRefresh([request], workspace, before, { ...after, accounts: [account, ...before.accounts] }, account.id));
    assert.throws(() => proveAccountRefresh([request], workspace, before, { ...after, otherSections: 'changed' }, account.id));
    for (const reads of [[request, request], [request, { route: 'snapshotPage' }], [{ route: 'snapshotPage' }]])
        assert.throws(() => proveAccountRefresh(reads, workspace, before, after, account.id));
    for (const change of [{ ...coordinates, target: '4' }, { ...coordinates, epochHash: evidenceDigest('wrong') },
        { ...coordinates, workspaceHash: evidenceDigest('wrong') }])
        assert.throws(() => proveAccountRefresh([{ ...request, change }], workspace, before, after, account.id));
});

test('patch observation rejects ambiguous request and wrong scope, version, epoch or empty patch', () => {
    const duplicate = new URL(url);
    duplicate.searchParams.append('epoch', epoch);
    assert.throws(() => readChangeCoordinates(duplicate));
    for (const invalid of [{ workspace_id: 'different' }, { ledger_seq: '4' }, { base_ledger_seq: '1' }, { epoch: 'bad' },
        { changes: [] }, { changes: null }, { changes: [{ ...body.changes[0], rows: [] }] }]) {
        assert.throws(() => readAccountPatch(JSON.stringify({ ...body, ...invalid }), coordinates));
    }
});

test('both arms require identical complete body and independently authenticated state', () => {
    const proof = { ...proveAccountRefresh([request], workspace, before, after, account.id), firstPage: evidenceDigest('page') };
    const { seq: base, epochHash } = before;
    const identity = { workspaceHash: coordinates.workspaceHash, v2: { seq: base, epochHash, authority: proof.base },
        v3: { seq: after.seq, epochHash, authority: proof.target }, refresh: proof };
    const report = (row, refresh = proof) => ({
        checks: { refresh }, requestReports: [{ flow: 'refreshed-snapshot', requests: [row] }],
    });
    const real = report(request);
    assert.equal(matchingAccountRefresh(real, report(request), identity), true);
    assert.equal(matchingAccountRefresh(real, report({ ...request, responseSha256: evidenceDigest('different') }), identity), false);
    assert.equal(matchingAccountRefresh(real, report(request, { ...proof, target: proof.base }), identity), false);
});
