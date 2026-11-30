const assert = require('node:assert/strict');
const { createHash } = require('node:crypto');
const { mkdtempSync, rmSync } = require('node:fs');
const { createServer } = require('node:http');
const { once } = require('node:events');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { DatabaseSync } = require('node:sqlite');
const { test } = require('node:test');

test('authenticated frozen blocks survive a checkpoint and send unchanged UTF-8 bytes', async () => {
    const { importRequestBody, openStore, request } = await import('../npm/lib/host.mjs');
    const directory = mkdtempSync(join(tmpdir(), 'ft-frozen-request-blocks-'));
    const beforeDirectory = process.env.FT_CLI_STATE_DIR;
    const beforeKey = process.env.FT_CLI_STORAGE_KEY;
    const storageKey = Buffer.alloc(32, 64).toString('base64');
    const text = JSON.stringify({ sample: 'a'.repeat(65_524) + '😺' + '账单\\\\\t'.repeat(22_000) });
    const digest = createHash('sha256').update(text).digest('hex');
    const prefix = 'scope.import.batch.file.frozen-request.generation.';
    let posts = 0;
    const server = createServer(async (incoming, outgoing) => {
        try {
            const body = Buffer.concat(await Array.fromAsync(incoming));
            assert.equal(incoming.headers['content-length'], String(Buffer.byteLength(text)));
            assert.equal(createHash('sha256').update(body).digest('hex'), digest);
            posts++;
            outgoing.writeHead(202).end('{}');
        } catch {
            outgoing.writeHead(422).end('{}');
        }
    });
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    const origin = `http://127.0.0.1:${server.address().port}`;
    let store;
    function open(createKey) {
        process.env.FT_CLI_STATE_DIR = directory;
        process.env.FT_CLI_STORAGE_KEY = storageKey;
        store = openStore(origin, createKey);
        assert.equal(store.error, undefined);
    }
    try {
        open(true);
        const ref = store.writeFrozenImportBlocks(prefix, text);
        assert.ok(ref.blocks > 2);
        assert.equal(ref.bytes, Buffer.byteLength(text));
        assert.equal(ref.sha256, digest);
        store.checkpoint();
        store.close(true);
        store = null;
        open(false);
        assert.equal(store.readFrozenImport(prefix, ref.blocks, ref.bytes, digest, true), text);
        const body = importRequestBody(ref.bytes, ref.blocks, ordinal => store.readFrozenImportBlock(prefix, ordinal));
        assert.equal((await request(origin, 'POST', '/api/v1/cash-import/write-set', null, body, {})).status, 202);
        assert.equal(posts, 1);
        store.close(true);
        store = null;

        const db = new DatabaseSync(join(directory, 'client.sqlite'));
        try {
            const copy = db.prepare(`INSERT INTO client_state(server, slot, wrapped_key, payload)
                SELECT server, ?, wrapped_key, payload FROM client_state WHERE slot=?`);
            assert.equal(copy.run('other.' + prefix + '0', prefix + '0').changes, 1);
            assert.equal(db.prepare('UPDATE client_state SET payload=zeroblob(length(payload)) WHERE slot=?')
                .run(prefix + (ref.blocks - 1)).changes, 1);
        } finally { db.close(); }
        open(false);
        assert.throws(() => store.readFrozenImportBlock('other.' + prefix, 0), /authenticate|auth tag|Unsupported state/i);
        assert.throws(() => store.readFrozenImport(prefix, ref.blocks, ref.bytes, digest), /authenticate|auth tag|Unsupported state/i);
        assert.equal(posts, 1);
    } finally {
        store?.close(false);
        await new Promise(resolve => server.close(resolve));
        if (beforeDirectory === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = beforeDirectory;
        if (beforeKey === undefined) delete process.env.FT_CLI_STORAGE_KEY;
        else process.env.FT_CLI_STORAGE_KEY = beforeKey;
        rmSync(directory, { recursive: true, force: true });
    }
});
