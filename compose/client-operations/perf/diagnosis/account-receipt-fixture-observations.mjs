import assert from 'node:assert/strict';
import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

const [benchmark] = process.argv.slice(2);
const file = join(benchmark, 'regular-host.mjs');
let source = readFileSync(file, 'utf8');
function replaceOnce(anchor, replacement) {
    assert.equal(source.split(anchor).length, 2, anchor);
    source = source.replace(anchor, replacement);
}

const record = '        requests.push(entry);';
replaceOnce(record, `        entry.fixtureWorkspace = incoming.headers['x-ft-workspace-id'];
        if (incoming.method === 'POST' && incoming.url.split('?')[0] === '/api/v1/accounts')
            entry.fixtureKey = incoming.headers['idempotency-key'];
${record}`);
const close = '            async close() {';
replaceOnce(close, `${close}
                const parsed = requests.map((entry) => {
                    const url = new URL(entry.path, this.origin);
                    return { entry, url, workspace: url.searchParams.get('workspace_id') ?? entry.fixtureWorkspace };
                });
                const creates = parsed.filter(({ entry, url }) => entry.method === 'POST' && url.pathname === '/api/v1/accounts');
                const original = creates[0];
                if (original) {
                    const key = original.entry.fixtureKey;
                    const workspace = original.workspace;
                    const receipt = key && workspace && this.receiptId(workspace, key);
                    const direct = parsed.filter(({ entry, url }) => entry.method === 'GET' &&
                        url.pathname === '/api/v1/cash-mutations/receipts/' + receipt);
                    const byKey = parsed.filter(({ entry, url }) => entry.method === 'GET' &&
                        url.pathname === '/api/v1/cash-mutations/receipts/by-key' && url.searchParams.get('key') === key);
                    const position = (row) => parsed.indexOf(row);
                    writeFileSync(join(artifacts, 'account-receipt-witness.json'), JSON.stringify({
                        accountCreates: creates.length,
                        createsSuccessful: creates.every(({ entry }) => entry.status === 201),
                        originalKeyPosts: creates.filter(({ entry }) => entry.fixtureKey === key).length,
                        permanentReceiptFound: Boolean(receipt),
                        originalWorkspaceMatches: Boolean(workspace) &&
                            [...direct, ...byKey].every((row) => row.workspace === workspace),
                        directReceipts: direct.length,
                        keyedReceiptsIncludingCreate: byKey.length,
                        readsSuccessful: [...direct, ...byKey].every(({ entry }) => entry.status === 200),
                        originalOrder: position(original) < position(byKey[0]) &&
                            position(byKey[0]) < position(direct[0]) &&
                            position(direct.at(-1)) < position(byKey[1]) &&
                            position(byKey.at(-1)) < position(creates[1]),
                        controllerPeakRssBytes: process.resourceUsage().maxRSS * 1024,
                    }, null, 2));
                }`);
writeFileSync(file, source);
