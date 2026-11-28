import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const [installDir, origin, token, email, workspace] = process.argv.slice(2);
assert(process.env.GITHUB_ACTIONS === 'true' && new URL(origin).hostname === '127.0.0.1');
const { openStore } = await import(pathToFileURL(resolve(installDir, 'node_modules/finance-tracker-cli/lib/host.mjs')));
const store = openStore(origin, false);
assert(!store.error);
try {
    const slot = store.workspaceSlot(token, email, workspace);
    store.observeDiagnosticSourceRead(slot);
    process.stdout.write(JSON.stringify({ read: true }));
} finally {
    store.close(false);
}
