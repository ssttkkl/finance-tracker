const assert = require('node:assert/strict');
const { mkdtempSync, rmSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { DatabaseSync, StatementSync } = require('node:sqlite');
const { test } = require('node:test');

test('one-shot encrypted state writes finalize their SQLite statements', async (t) => {
    const { pathToFileURL } = require('node:url');
    const { openStore } = await import(pathToFileURL(join(__dirname, '../npm/lib/host.mjs')));
    const root = mkdtempSync(join(tmpdir(), 'ft-state-write-lifetime-'));
    const savedRoot = process.env.FT_CLI_STATE_DIR;
    const savedKey = process.env.FT_CLI_STORAGE_KEY;
    process.env.FT_CLI_STATE_DIR = root;
    const key = Buffer.alloc(32, 9).toString('base64');
    process.env.FT_CLI_STORAGE_KEY = key;
    const prepare = DatabaseSync.prototype.prepare;
    const writes = [];
    const sqlFailure = new Error('SQL write failed');
    const cleanupFailure = new Error('statement cleanup failed');
    let simulate = 'none';
    t.mock.method(DatabaseSync.prototype, 'prepare', function (sql) {
        const statement = prepare.call(this, sql);
        if (!sql.startsWith('INSERT OR REPLACE INTO client_state VALUES')) return statement;
        writes.push(statement);
        if (simulate === 'no-close') return { run: (...args) => statement.run(...args) };
        if (simulate === 'sql-error') return {
            run() { throw sqlFailure; },
            close() { throw cleanupFailure; },
        };
        return statement;
    });
    let store;
    try {
        store = openStore('https://state-write-lifetime.test', true);
        const payload = 'original \u0001 😀'.repeat(20_000);
        store.write('ordinary', payload);
        if (typeof StatementSync.prototype.close === 'function')
            assert.throws(() => writes[0].columns(), /finalized/);
        store.checkpoint();
        assert.equal(store.read('ordinary'), payload);

        simulate = 'no-close';
        store.write('fallback', payload);
        assert.equal(store.read('fallback'), payload);
        simulate = 'sql-error';
        assert.throws(() => store.write('failed', payload), (error) => error === sqlFailure);
        assert.equal(store.read('failed'), null);

        store.close(true);
        process.env.FT_CLI_STORAGE_KEY = key;
        store = openStore('https://state-write-lifetime.test', false);
        assert.equal(store.error, undefined);
        assert.equal(store.read('fallback'), payload);
    } finally {
        store?.close?.(false);
        if (savedRoot === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = savedRoot;
        if (savedKey === undefined) delete process.env.FT_CLI_STORAGE_KEY;
        else process.env.FT_CLI_STORAGE_KEY = savedKey;
        rmSync(root, { recursive: true, force: true });
    }
});

test('cash review workspaces isolate blocks and cannot survive a checkpoint or interrupted connection', async () => {
    const { spawnSync } = require('node:child_process');
    const { pathToFileURL } = require('node:url');
    const host = pathToFileURL(join(__dirname, '../npm/lib/host.mjs')).href;
    const { openStore } = await import(host);
    const root = mkdtempSync(join(tmpdir(), 'ft-review-workspace-'));
    const env = { ...process.env, FT_CLI_STATE_DIR: root, FT_CLI_STORAGE_KEY: Buffer.alloc(32, 7).toString('base64') };
    const origin = 'https://review-workspace.test';
    const open = () => {
        Object.assign(process.env, { FT_CLI_STATE_DIR: root, FT_CLI_STORAGE_KEY: env.FT_CLI_STORAGE_KEY });
        return openStore(origin, true);
    };
    const previousRoot = process.env.FT_CLI_STATE_DIR;
    const previousKey = process.env.FT_CLI_STORAGE_KEY;
    try {
        let store = open();
        store.write('durable', 'original frozen command');
        store.checkpoint();
        const first = store.openImportWorkset('workspace.batch-one');
        const second = store.openImportWorkset('workspace.batch-two');
        const concurrent = store.openImportWorkset('workspace.batch-one');
        const payload = '原始\u0001😀'.repeat(16000);
        first.write(0, payload);
        second.write(0, 'other batch');
        concurrent.write(0, 'another generation');
        assert.equal(first.read(0), payload);
        assert.equal(second.read(0), 'other batch');
        assert.equal(concurrent.read(0), 'another generation');
        assert.throws(() => first.read(1), /missing/);
        assert.throws(() => first.write(0, 'overwritten'), /UNIQUE/);
        assert.throws(() => store.checkpoint(), /review workspace/);
        first.close();
        assert.throws(() => first.read(0), /closed/);
        assert.equal(second.read(0), 'other batch');
        second.close();
        concurrent.close();
        store.checkpoint();
        store.close(true);

        const child = spawnSync(process.execPath, ['--input-type=module', '--eval', `
            import { openStore } from ${JSON.stringify(host)};
            const store = openStore(${JSON.stringify(origin)}, false);
            store.openImportWorkset('workspace.batch-one').write(0, 'interrupted');
            store.write('durable', 'uncommitted change');
            process.kill(process.pid, 'SIGKILL');
        `], { env });
        assert.equal(child.signal, 'SIGKILL');
        store = open();
        assert.equal(store.read('durable'), 'original frozen command');
        const reopened = store.openImportWorkset('workspace.batch-one');
        assert.throws(() => reopened.read(0), /missing/);
        reopened.close();
        assert.deepEqual(store.slots(''), ['durable']);
        store.close(true);
    } finally {
        if (previousRoot === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = previousRoot;
        if (previousKey === undefined) delete process.env.FT_CLI_STORAGE_KEY;
        else process.env.FT_CLI_STORAGE_KEY = previousKey;
        rmSync(root, { recursive: true, force: true });
    }
});

test('the file review workspace releases the main state transaction and recovers killed generations', async () => {
    const { spawnSync } = require('node:child_process');
    const { readdirSync } = require('node:fs');
    const { pathToFileURL } = require('node:url');
    const host = pathToFileURL(join(__dirname, '../npm/lib/host.mjs')).href;
    const { openStore } = await import(host);
    const root = mkdtempSync(join(tmpdir(), 'ft-review-media-'));
    const origin = 'https://review-media.test';
    const key = Buffer.alloc(32, 19).toString('base64');
    const previousRoot = process.env.FT_CLI_STATE_DIR;
    const previousKey = process.env.FT_CLI_STORAGE_KEY;
    const open = () => {
        Object.assign(process.env, { FT_CLI_STATE_DIR: root, FT_CLI_STORAGE_KEY: key });
        return openStore(origin, true);
    };
    const child = (code) => spawnSync(process.execPath, ['--input-type=module', '--eval', `
        import { openStore } from ${JSON.stringify(host)};
        const store = openStore(${JSON.stringify(origin)}, false);
        if (store.error) throw new Error(store.error);
        ${code}
    `], { env: { ...process.env, FT_CLI_STATE_DIR: root, FT_CLI_STORAGE_KEY: key }, timeout: 5000 });
    try {
        let store = open();
        store.write('durable', 'original');
        store.releaseImportRead();
        const work = store.openImportWorkset('same-batch');
        work.write(0, 'in-progress');
        assert.equal(child("store.write('other-batch', 'complete'); store.close(true);").status, 0);
        assert.equal(work.read(0), 'in-progress');
        store.resumeImportWrite();
        assert.equal(store.read('other-batch'), 'complete');
        store.close(true);
        const killed = child(`
            store.releaseImportRead();
            store.openImportWorkset('same-batch').write(0, 'abandoned');
            process.kill(process.pid, 'SIGKILL');
        `);
        assert.equal(killed.signal, 'SIGKILL');
        store = open();
        assert.equal(store.read('durable'), 'original');
        const recovered = store.openImportWorkset('same-batch');
        assert.throws(() => recovered.read(0), /missing/);
        recovered.close();
        store.close(true);
        assert.equal(readdirSync(root).filter(name => name.startsWith('.cash-review-')).length, 0);
    } finally {
        if (previousRoot === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = previousRoot;
        if (previousKey === undefined) delete process.env.FT_CLI_STORAGE_KEY;
        else process.env.FT_CLI_STORAGE_KEY = previousKey;
        rmSync(root, { recursive: true, force: true });
    }
});

test('isolated review display synchronizes once before exposing authenticated blocks', async (t) => {
    const fs = require('node:fs');
    const { syncBuiltinESMExports } = require('node:module');
    const { openStore } = await import('../npm/lib/host.mjs');
    const root = mkdtempSync(join(tmpdir(), 'ft-review-display-sync-'));
    const savedRoot = process.env.FT_CLI_STATE_DIR;
    const savedKey = process.env.FT_CLI_STORAGE_KEY;
    const key = Buffer.alloc(32, 16).toString('base64');
    const origin = 'https://review-display-sync.test';
    const fsync = fs.fsyncSync;
    const write = fs.writeSync;
    const failure = Object.assign(new Error('scratch writeback failed'), { code: 'ENOSPC' });
    let syncs = 0;
    let fail = false;
    let noProgress = false;
    let descriptor;
    let store;
    try {
        process.env.FT_CLI_STATE_DIR = root;
        process.env.FT_CLI_STORAGE_KEY = key;
        t.mock.method(fs, 'fsyncSync', (fd) => {
            syncs++;
            descriptor = fd;
            if (fail) throw failure;
            return fsync(fd);
        });
        t.mock.method(fs, 'writeSync', (fd, ...args) => noProgress ? 0 : write(fd, ...args));
        syncBuiltinESMExports();
        store = openStore(origin, true);
        store.write('durable', 'original frozen request');
        store.checkpoint();

        const ordinary = store.openImportWorkset('same-batch');
        ordinary.write(0, 'ordinary');
        assert.equal(syncs, 1);
        ordinary.close();

        const empty = store.openImportDisplayWorkset('same-batch');
        empty.sync();
        assert.equal(syncs, 1);
        empty.close();

        const short = store.openImportDisplayWorkset('same-batch');
        noProgress = true;
        assert.throws(() => short.write(0, 'short write'), /did not progress/);
        noProgress = false;
        assert.throws(() => short.read(0), /not synchronized/);
        assert.equal(syncs, 1);
        short.close();

        const display = store.openImportDisplayWorkset('same-batch');
        display.write(0, 'first');
        display.write(1, 'last');
        assert.equal(syncs, 1);
        assert.throws(() => display.read(0), /not synchronized/);
        fail = true;
        assert.throws(() => display.sync(), error => error === failure);
        assert.throws(() => display.read(0), /not synchronized/);
        fail = false;
        display.sync();
        assert.equal(syncs, 3);
        assert.equal(display.read(0), 'first');
        assert.equal(display.read(1), 'last');
        const byte = Buffer.alloc(1);
        fs.readSync(descriptor, byte, 0, 1, 0);
        byte[0] ^= 1;
        fs.writeSync(descriptor, byte, 0, 1, 0);
        assert.throws(() => display.read(0), /authenticate/);
        display.close();
        store.close(false);
        process.env.FT_CLI_STORAGE_KEY = key;
        store = openStore(origin, false);
        assert.equal(store.read('durable'), 'original frozen request');
        assert.equal(fs.readdirSync(root).filter(name => name.startsWith('.cash-review-')).length, 0);
    } finally {
        store?.close?.(false);
        t.mock.restoreAll();
        syncBuiltinESMExports();
        if (savedRoot === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = savedRoot;
        if (savedKey === undefined) delete process.env.FT_CLI_STORAGE_KEY;
        else process.env.FT_CLI_STORAGE_KEY = savedKey;
        rmSync(root, { recursive: true, force: true });
    }
});

test('encrypted state avoids full-buffer copies and still rejects a modified tag', async () => {
    const root = mkdtempSync(join(tmpdir(), 'ft-encrypted-storage-'));
    const originalRoot = process.env.FT_CLI_STATE_DIR;
    const originalKey = process.env.FT_CLI_STORAGE_KEY;
    process.env.FT_CLI_STATE_DIR = root;
    const key = Buffer.alloc(32, 71).toString('base64');
    process.env.FT_CLI_STORAGE_KEY = key;
    const { openStore } = await import('../npm/lib/host.mjs');
    const server = 'https://storage.test';
    const bytes = 2 * 1024 ** 2;
    const data = 'a'.repeat(bytes);
    const concat = Buffer.concat;
    const from = Buffer.from;
    let intermediateCopies = 0;
    const store = openStore(server, true);
    try {
        Buffer.concat = function (...args) {
            const buffer = concat.apply(this, args);
            if (buffer.byteLength === bytes) intermediateCopies++;
            return buffer;
        };
        Buffer.from = function (...args) {
            if (ArrayBuffer.isView(args[0]) && args[0].byteLength === bytes + 28) intermediateCopies++;
            return from.apply(this, args);
        };
        try {
            store.write('operation', data);
            assert.equal(store.read('operation'), data);
            const firstEnvelope = store.read('operation', null, true);
            const stamp = store.stateStamp('operation');
            assert.equal(firstEnvelope.text, data);
            assert.equal(firstEnvelope.stamp, stamp);
            assert.match(firstEnvelope.digest, /^[a-f0-9]{64}$/);
            assert.equal(store.read('operation', null, true).digest, firstEnvelope.digest);
            store.write('operation', data);
            assert.notEqual(store.stateStamp('operation'), stamp);
            assert.notEqual(store.read('operation', null, true).digest, firstEnvelope.digest);
            const version = store.dataVersion();
            store.checkpoint();
            assert.equal(store.dataVersion(), version);

            const exec = DatabaseSync.prototype.exec;
            DatabaseSync.prototype.exec = function (sql) {
                if (sql !== 'COMMIT; BEGIN IMMEDIATE') return exec.call(this, sql);
                exec.call(this, 'COMMIT');
                const peer = new DatabaseSync(join(root, 'client.sqlite'));
                try {
                    peer.prepare('INSERT INTO client_state SELECT server, slot || ?, wrapped_key, payload FROM client_state WHERE slot = ?')
                        .run('.other', 'operation');
                } finally {
                    peer.close();
                    exec.call(this, 'BEGIN IMMEDIATE');
                }
            };
            try {
                const observed = store.stateStamp('operation');
                store.checkpoint();
                assert.notEqual(store.dataVersion(), version);
                assert.equal(store.stateStamp('operation'), observed);
            } finally {
                DatabaseSync.prototype.exec = exec;
            }
        } finally {
            Buffer.concat = concat;
            Buffer.from = from;
            store.close(true);
        }

        const database = new DatabaseSync(join(root, 'client.sqlite'));
        try {
            const { payload } = database.prepare('SELECT payload FROM client_state WHERE slot = ?').get('operation');
            payload[12] ^= 1;
            database.prepare('UPDATE client_state SET payload = ? WHERE slot = ?').run(payload, 'operation');
        } finally {
            database.close();
        }
        process.env.FT_CLI_STORAGE_KEY = key;
        const reopened = openStore(server, false);
        assert.equal(reopened.error, undefined);
        try {
            assert.throws(() => reopened.read('operation'));
            assert.throws(() => reopened.read('operation', null, true));
            assert.throws(() => reopened.read('operation.other', null, true));
        } finally {
            reopened.close(false);
        }
        assert.equal(intermediateCopies, 0);
    } finally {
        if (originalRoot === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = originalRoot;
        if (originalKey === undefined) delete process.env.FT_CLI_STORAGE_KEY;
        else process.env.FT_CLI_STORAGE_KEY = originalKey;
        rmSync(root, { recursive: true, force: true });
    }
});

test('large state writes preserve UTF-8 boundaries without whole plaintext buffers', async () => {
    const root = mkdtempSync(join(tmpdir(), 'ft-encrypted-text-'));
    const previousRoot = process.env.FT_CLI_STATE_DIR;
    const previousKey = process.env.FT_CLI_STORAGE_KEY;
    process.env.FT_CLI_STATE_DIR = root;
    process.env.FT_CLI_STORAGE_KEY = Buffer.alloc(32, 71).toString('base64');
    const { openStore } = await import('../npm/lib/host.mjs');
    const text = `${'a'.repeat(64 * 1024 - 1)}𐐷${'人民币'.repeat(128 * 1024)}`;
    const from = Buffer.from;
    const concat = Buffer.concat;
    let fullCopies = 0;
    const store = openStore('https://storage.test', true);
    try {
        Buffer.from = function (...args) {
            if (typeof args[0] === 'string' && args[0].length >= text.length) fullCopies++;
            return from.apply(this, args);
        };
        Buffer.concat = function (...args) {
            const buffer = concat.apply(this, args);
            if (buffer.byteLength >= Buffer.byteLength(text)) fullCopies++;
            return buffer;
        };
        store.write('large', text);
        assert.equal(store.read('large'), text);
        assert.equal(fullCopies, 0);
    } finally {
        Buffer.from = from;
        Buffer.concat = concat;
        try { store.close(true); } finally {
            if (previousRoot === undefined) delete process.env.FT_CLI_STATE_DIR;
            else process.env.FT_CLI_STATE_DIR = previousRoot;
            if (previousKey === undefined) delete process.env.FT_CLI_STORAGE_KEY;
            else process.env.FT_CLI_STORAGE_KEY = previousKey;
            rmSync(root, { recursive: true, force: true });
        }
    }
});

test('the frozen request is stored byte for byte without one large JSON encoding', async () => {
    const root = mkdtempSync(join(tmpdir(), 'ft-frozen-state-text-'));
    const previousRoot = process.env.FT_CLI_STATE_DIR;
    const previousKey = process.env.FT_CLI_STORAGE_KEY;
    process.env.FT_CLI_STATE_DIR = root;
    process.env.FT_CLI_STORAGE_KEY = Buffer.alloc(32, 71).toString('base64');
    const { openStore } = await import('../npm/lib/host.mjs');
    const controls = String.fromCharCode(...Array.from({ length: 32 }, (_, index) => index));
    const request = `${'a'.repeat(64 * 1024 - 1)}𐐷${'中文"\\\t\u0000'.repeat(260_000)}${controls}\udc00x\ud800`;
    const metadata = '{"revision":9223372036854775807,"submission":{"key":"synthetic","request":"","baseRejected":false}}';
    const expected = metadata.replace('""', JSON.stringify(request));
    const stringify = JSON.stringify;
    const transferDescriptor = Object.getOwnPropertyDescriptor(ArrayBuffer.prototype, 'transfer');
    const transfer = ArrayBuffer.prototype.transfer;
    let transferredBytes = 0;
    let fullEncodings = 0;
    let chunkEncodings = 0;
    const store = openStore('https://storage.test', true);
    try {
        JSON.stringify = function (...args) {
            const encoded = stringify.apply(this, args);
            if (encoded?.length >= request.length) fullEncodings++;
            if (typeof args[0] === 'string' && args[0].length >= 64 * 1024 - 1) chunkEncodings++;
            return encoded;
        };
        if (typeof transfer === 'function') {
            ArrayBuffer.prototype.transfer = function (size) {
                transferredBytes += this.byteLength;
                return transfer.call(this, size);
            };
        }
        store.writeFrozenImportBatch('frozen', metadata, request);
        if (typeof transfer === 'function') assert.equal(transferredBytes, Buffer.byteLength(expected));
        assert.equal(store.read('frozen') === expected, true);
        assert.equal(fullEncodings, 0);
        assert.ok(chunkEncodings <= Math.ceil(request.length / (64 * 1024 - 1)));
        if (typeof transfer === 'function') {
            ArrayBuffer.prototype.transfer = function () { throw new TypeError('Backing store is not transferable'); };
            store.writeFrozenImportBatch('frozen', metadata, request);
            assert.equal(store.read('frozen') === expected, true);
            ArrayBuffer.prototype.transfer = undefined;
            store.writeFrozenImportBatch('frozen', metadata, request);
            assert.equal(store.read('frozen') === expected, true);
            ArrayBuffer.prototype.transfer = transfer;
        }
        assert.throws(() => store.writeFrozenImportBatch('frozen', metadata.replace('""', '"unexpected"'), request));
        assert.equal(store.read('frozen') === expected, true);
        store.beginReviewPublication();
        store.writeFrozenImportBatch('frozen', metadata, request + 'replaced');
        store.rollbackReviewPublication();
        assert.equal(store.read('frozen') === expected, true);
        const collision = metadata.replace('"submission":', '"decoy":"\\u0000ft.import.request","submission":');
        store.writeFrozenImportBatch('collision', collision, request);
        assert.equal(store.read('collision') === collision.replace('""', stringify(request)), true);

        const reviewMetadata = '{"planId":"synthetic","revision":9223372036854775807,"ledgerSeq":"9","command":{"rulesVersion":"cash-rules-v1","request":"","resultInput":"\ud800{}"}}';
        const expectedReview = reviewMetadata.toWellFormed().replace('"request":""', '"request":' + stringify(request.toWellFormed()));
        fullEncodings = 0;
        chunkEncodings = 0;
        store.writeFrozenImportBatch('review', reviewMetadata, request, 'command');
        assert.equal(store.read('review') === expectedReview, true);
        assert.equal(fullEncodings, 0);
        assert.ok(chunkEncodings <= Math.ceil(request.length / (64 * 1024 - 1)));
        assert.throws(() => store.writeFrozenImportBatch('review', reviewMetadata, request, 'submission'));
        assert.equal(store.read('review') === expectedReview, true);
    } finally {
        if (transferDescriptor) Object.defineProperty(ArrayBuffer.prototype, 'transfer', transferDescriptor);
        else delete ArrayBuffer.prototype.transfer;
        JSON.stringify = stringify;
        try { store.close(true); } finally {
            if (previousRoot === undefined) delete process.env.FT_CLI_STATE_DIR;
            else process.env.FT_CLI_STATE_DIR = previousRoot;
            if (previousKey === undefined) delete process.env.FT_CLI_STORAGE_KEY;
            else process.env.FT_CLI_STORAGE_KEY = previousKey;
            rmSync(root, { recursive: true, force: true });
        }
    }
});

test('large import text round-trips through the old encrypted state JSON shape', async () => {
    const { splitLargeImportRequest } = await import('../npm/lib/host.mjs');
    const request = JSON.stringify({ amount: '0.10', currency: 'USD', opaque: '说明😀"\\'.repeat(180_000) });
    const threshold = 1024 * 1024;
    const metadata = '{"revision":9223372036854775807,"submission":{"key":"synthetic","request":"","baseRejected":false}}';
    const frozen = metadata.replace('""', JSON.stringify(request));
    assert.deepEqual(splitLargeImportRequest(frozen, 'submission', threshold), { metadata, request });
    const reviewed = '{"revision":9223372036854775807,"command":{"request":' + JSON.stringify(request) + '}}';
    assert.equal(splitLargeImportRequest(reviewed, 'command', threshold).request, request);
    assert.equal(splitLargeImportRequest(frozen, 'command', threshold), null);
    assert.equal(splitLargeImportRequest('{"result":' + JSON.stringify(request) + '}', 'submission', threshold), null);
    assert.equal(splitLargeImportRequest(frozen.slice(0, -1), 'submission', threshold), null);
    const duplicateRevision = frozen.replace('"revision":', '"revision":"malformed","revision":');
    const duplicateRequest = frozen.replace('"request":', '"request":1,"request":');
    const escapedDuplicateRequest = frozen.replace('"request":', '"reques\\u0074":1,"request":');
    assert.equal(splitLargeImportRequest(duplicateRevision, 'submission', threshold), null);
    assert.equal(splitLargeImportRequest(duplicateRequest, 'submission', threshold), null);
    assert.equal(splitLargeImportRequest(escapedDuplicateRequest, 'submission', threshold), null);
});

test('paged HTTP responses bound the body and decode split UTF-8 without treating network loss as a page', async () => {
    const { createServer } = require('node:http');
    const { once } = require('node:events');
    const { gzipSync } = require('node:zlib');
    const { request } = await import('../build/npm/lib/host.mjs');
    const value = Buffer.from('{"page":"账😀"}');
    const zipped = gzipSync(value);
    const expansion = gzipSync(Buffer.alloc(2048, 97));
    const server = createServer((incoming, response) => {
        if (incoming.url === '/identity') {
            response.setHeader('X-FT-Read-Pages', '1');
            response.write(value.subarray(0, 11));
            response.end(value.subarray(11));
        } else if (incoming.url === '/oversize') {
            response.setHeader('Content-Length', value.length);
            response.end(value);
        } else if (incoming.url === '/oversize-without-length') {
            response.write(value);
            response.end(value);
        } else if (incoming.url === '/gzip') {
            response.writeHead(200, { 'Content-Encoding': 'gzip', 'Content-Length': zipped.length });
            response.end(zipped);
        } else if (incoming.url === '/gzip-no-length') {
            response.writeHead(200, { 'Content-Encoding': 'gzip' });
            response.write(zipped);
            response.end();
        } else if (incoming.url === '/gzip-expansion') {
            response.writeHead(200, { 'Content-Encoding': 'gzip', 'Content-Length': expansion.length });
            response.end(expansion);
        } else if (incoming.url === '/invalid-utf8') {
            response.end(Buffer.from([0xc3, 0x28]));
        } else if (incoming.url === '/denied') {
            response.writeHead(403, { 'Content-Length': value.length });
            response.end(value);
        } else if (incoming.url === '/dropped') {
            response.writeHead(200, { 'Content-Length': value.length });
            response.write(value.subarray(0, 4), () => response.destroy());
        }
    });
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    const origin = `http://127.0.0.1:${server.address().port}`;
    async function send(path, limit) { return request(origin, 'GET', path, null, null, {}, limit); }
    try {
        const valid = await send('/identity', value.length);
        assert.equal(valid.body, value.toString());
        assert.equal(valid.readPages, '1');
        assert.equal((await send('/gzip', zipped.length)).body, value.toString());
        for (const [path, limit] of [
            ['/oversize', value.length - 1],
            ['/oversize-without-length', value.length],
            ['/gzip', value.length],
            ['/gzip-no-length', zipped.length],
            ['/gzip-expansion', expansion.length + 1],
            ['/invalid-utf8', value.length],
        ]) assert.equal((await send(path, limit)).status, -2, path);
        assert.equal((await send('/denied', 1)).status, 403);
        assert.equal((await send('/dropped', value.length)).status, 0);
    } finally {
        server.closeAllConnections();
        await new Promise((done) => server.close(done));
    }
});

test('a cash write set is uploaded in bounded chunks with unchanged UTF-8 and key', async () => {
    const { createServer } = require('node:http');
    const { once } = require('node:events');
    const { request } = await import('../npm/lib/host.mjs');
    const prefix = '{"text":"';
    const boundary = 'a'.repeat(64 * 1024 - prefix.length - 1);
    const body = prefix + boundary + '𐐷' + '测试😀'.repeat(240_000) + '"}';
    const expected = Buffer.from(body, 'utf8');
    const received = [];
    let droppedHits = 0;
    const server = createServer(async (incoming, response) => {
        if (incoming.url.endsWith('=drop')) {
            droppedHits++;
            incoming.once('data', () => incoming.destroy());
            return;
        }
        const bytes = Buffer.concat(await Array.fromAsync(incoming));
        received.push({ header: incoming.headers['content-length'], key: incoming.headers['idempotency-key'], bytes });
        response.writeHead(202, { 'Content-Type': 'application/json' }).end('{"status":"accepted"}');
    });
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    const origin = `http://127.0.0.1:${server.address().port}`;
    const headers = { 'Idempotency-Key': 'synthetic-original', 'Content-Type': 'application/json' };
    const originalFetch = globalThis.fetch;
    const streaming = [];
    const chunkSizes = [];
    globalThis.fetch = (url, options) => {
        const stream = options.body instanceof ReadableStream;
        streaming.push(stream);
        if (stream) options = { ...options, body: options.body.pipeThrough(new TransformStream({
            transform(chunk, controller) {
                chunkSizes.push(chunk.byteLength);
                controller.enqueue(chunk);
            },
        })) };
        return originalFetch(url, options);
    };
    try {
        const accepted = await request(origin, 'POST', '/api/v1/cash-import/write-set?workspace_id=test', null, body, headers);
        assert.equal(accepted.status, 202);
        assert.equal(received.length, 1);
        assert.equal(Number(received[0].header), expected.length);
        assert.equal(received[0].key, headers['Idempotency-Key']);
        assert.equal(received[0].bytes.equals(expected), true);
        const dropped = await request(origin, 'POST', '/api/v1/cash-import/write-set?workspace_id=drop', null, body, headers);
        assert.ok(dropped.status === 0 || dropped.status === -1);
        assert.equal(dropped.body, '');
        assert.equal(droppedHits, 1);
        assert.deepEqual(streaming, [true, true]);
        assert.ok(chunkSizes.length > 2);
        assert.ok(Math.max(...chunkSizes) <= 4 * 64 * 1024);
    } finally {
        globalThis.fetch = originalFetch;
        server.closeAllConnections();
        await new Promise(resolve => server.close(resolve));
    }
});

test('review publication rolls back prior batch and every replaced display block together', async () => {
    const { openStore } = await import('../npm/lib/host.mjs');
    const root = mkdtempSync(join(tmpdir(), 'ft-review-publication-'));
    const previousRoot = process.env.FT_CLI_STATE_DIR;
    const previousKey = process.env.FT_CLI_STORAGE_KEY;
    try {
        process.env.FT_CLI_STATE_DIR = root;
        process.env.FT_CLI_STORAGE_KEY = Buffer.alloc(32, 3).toString('base64');
        const server = 'https://review-publication.test';
        let store = openStore(server, true);
        store.write('batch', 'original');
        store.write('file', 'captured source');
        store.write('block-0', 'old display');
        store.checkpoint();

        const slots = ['batch', 'file', 'block-0'];
        const original = store.reviewCiphertextDigest(slots);
        assert.notEqual(store.reviewCiphertextDigest([...slots].reverse()), original);

        store.beginReviewPublication();
        store.write('batch', 'new batch');
        store.remove('block-0');
        store.write('block-1', 'partial replacement');
        assert.throws(() => store.reviewCiphertextDigest(slots), /ciphertext/);
        store.rollbackReviewPublication();
        store.close(true);

        process.env.FT_CLI_STORAGE_KEY = Buffer.alloc(32, 3).toString('base64');
        store = openStore(server, false);
        assert.equal(store.reviewCiphertextDigest(slots), original);
        assert.equal(store.read('batch'), 'original');
        assert.equal(store.read('block-0'), 'old display');
        assert.equal(store.read('block-1'), null);
        store.write('file', 'replacement');
        assert.notEqual(store.reviewCiphertextDigest(slots), original);
        store.close(false);
    } finally {
        if (previousRoot === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = previousRoot;
        if (previousKey === undefined) delete process.env.FT_CLI_STORAGE_KEY;
        else process.env.FT_CLI_STORAGE_KEY = previousKey;
        rmSync(root, { recursive: true, force: true });
    }
});

test('large archive writes preserve the complete parent record and its ciphertext fingerprint', async () => {
    const root = mkdtempSync(join(tmpdir(), 'ft-streamed-archive-'));
    const previousRoot = process.env.FT_CLI_STATE_DIR;
    const previousKey = process.env.FT_CLI_STORAGE_KEY;
    process.env.FT_CLI_STATE_DIR = root;
    process.env.FT_CLI_STORAGE_KEY = Buffer.alloc(32, 31).toString('base64');
    const { openStore } = await import('../npm/lib/host.mjs');
    const store = openStore('https://archive-storage.test', true);
    try {
        const slot = 'workspace.import.batch';
        const template = '{"id":"batch","revision":9223372036854775807,"files":[],"result":"","attempt":1}';
        const result = 'a'.repeat(64 * 1024 - 1) + '😀\u0000"E:\\目录\n\r\t\b\f\u000b\u001f\u2028\u2029\ud800\udc00\ud801';
        const expected = template.replace('"result":""', () => '"result":' + JSON.stringify(result.toWellFormed()));
        const fingerprint = store.writeImportArchive(slot, template, result);
        assert.equal(store.read(slot), expected);
        assert.equal(fingerprint, store.stateFingerprint(slot));
        assert.throws(() => store.writeImportArchive(slot, template.replace('"result":""', '"result":null'), result),
            /Invalid import archive metadata/);
        assert.throws(() => store.writeImportArchive(slot, template.replace('"attempt":1', '"result":""'), result),
            /Invalid import archive metadata/);
        assert.equal(store.stateFingerprint(slot), fingerprint);
    } finally {
        store.close(false);
        if (previousRoot === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = previousRoot;
        if (previousKey === undefined) delete process.env.FT_CLI_STORAGE_KEY;
        else process.env.FT_CLI_STORAGE_KEY = previousKey;
        rmSync(root, { recursive: true, force: true });
    }
});

test('a raw reviewed envelope authenticates metadata and the UTF-8 stream before it can be sent', async () => {
    const root = mkdtempSync(join(tmpdir(), 'ft-reviewed-wire-'));
    const previousRoot = process.env.FT_CLI_STATE_DIR;
    const previousKey = process.env.FT_CLI_STORAGE_KEY;
    process.env.FT_CLI_STATE_DIR = root;
    process.env.FT_CLI_STORAGE_KEY = Buffer.alloc(32, 11).toString('base64');
    const { bindReviewedWire, openStore, request } = await import('../npm/lib/host.mjs');
    const { createServer } = require('node:http');
    const { once } = require('node:events');
    const received = [];
    const server = createServer(async (incoming, response) => {
        const bytes = Buffer.concat(await Array.fromAsync(incoming));
        received.push({ headers: incoming.headers, bytes });
        response.writeHead(202).end('{"status":"accepted"}');
    });
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    const origin = `http://127.0.0.1:${server.address().port}`;
    const endpoint = '/api/v1/cash-import/write-set?workspace_id=test';
    const slot = 'workspace.import.batch.file.reviewed';
    const metadata = '{"planId":"p","revision":2,"ledgerSeq":"4","command":{"rulesVersion":"rules","request":"","resultInput":"input"}}';
    const text = JSON.stringify({ notes: 'a'.repeat(64 * 1024 - 11) + '😀目录' +
        ('a' + String.fromCharCode(34, 92)).repeat(330_000) + String.fromCharCode(8232, 8233) });
    try {
        const store = openStore(origin, true);
        store.writeFrozenImportBatch(slot, metadata, text, "command");
        const tooLargeForWire = store.readReviewedWire(slot, 1);
        assert.equal(tooLargeForWire.source, undefined);
        assert.equal(JSON.parse(tooLargeForWire.text).command.request, text);
        const unusual = slot + '.unusual';
        const uncommonEscape = text + String.fromCharCode(0, 55301);
        store.writeFrozenImportBatch(unusual, metadata, uncommonEscape, "command");
        const fallback = store.readReviewedWire(unusual, 64 * 1024 * 1024);
        assert.equal(fallback.source, undefined);
        assert.ok(JSON.parse(fallback.text).command.request === uncommonEscape.toWellFormed());
        const duplicate = slot + '.duplicate';
        store.write(duplicate, tooLargeForWire.text.replace('"command":{', '"command":{"request":"other",'));
        assert.equal(store.readReviewedWire(duplicate, 64 * 1024 * 1024).source, undefined);
        const wire = store.readReviewedWire(slot, 64 * 1024 * 1024);
        assert.equal(wire.metadata, metadata);
        assert.deepEqual(Object.keys(wire.source), []);
        assert.match(wire.digest, /^[a-f0-9]{64}$/);
        const headers = { 'Content-Type': 'application/json', 'Idempotency-Key': 'wire-original' };
        const send = (path = endpoint, token = 'wire-session', requestHeaders = headers) =>
            request(origin, 'POST', path, token, wire.source, requestHeaders);
        await assert.rejects(send(), /Invalid reviewed import request/);
        bindReviewedWire(wire.source, 'wire-session', 'test', 'wire-original');
        await assert.rejects(send(endpoint, 'other-session'), /Invalid reviewed import request/);
        await assert.rejects(send(endpoint.replace('=test', '=other')), /Invalid reviewed import request/);
        await assert.rejects(send(endpoint, 'wire-session', { ...headers, 'Idempotency-Key': 'other-operation' }),
            /Invalid reviewed import request/);
        assert.equal(received.length, 0);
        assert.equal((await send()).status, 202);
        assert.equal(received.length, 1);
        assert.deepEqual(received[0].bytes, Buffer.from(text, 'utf8'));
        assert.equal(received[0].headers['content-length'], String(Buffer.byteLength(text)));
        assert.equal(received[0].headers['idempotency-key'], 'wire-original');
        assert.equal(received[0].headers['content-encoding'], undefined);
        store.checkpoint();
        store.close(true);

        const peer = new DatabaseSync(join(root, 'client.sqlite'));
        try {
            const row = peer.prepare('SELECT payload FROM client_state WHERE slot = ?').get(slot);
            for (const byte of [12, 28, row.payload.length - 1]) {
                const payload = Uint8Array.from(row.payload);
                payload[byte] ^= 1;
                peer.prepare('UPDATE client_state SET payload = ? WHERE slot = ?').run(payload, slot);
                process.env.FT_CLI_STORAGE_KEY = Buffer.alloc(32, 11).toString('base64');
                const damaged = openStore(origin, false);
                try { assert.throws(() => damaged.readReviewedWire(slot, 64 * 1024 * 1024)); }
                finally { damaged.close(false); }
                assert.equal(received.length, 1);
            }
        } finally { peer.close(); }
    } finally {
        server.closeAllConnections();
        await new Promise((done) => server.close(done));
        if (previousRoot === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = previousRoot;
        if (previousKey === undefined) delete process.env.FT_CLI_STORAGE_KEY;
        else process.env.FT_CLI_STORAGE_KEY = previousKey;
        rmSync(root, { recursive: true, force: true });
    }
});

test('cash preparation sidecar verifies the exact original envelope after reopening', async t => {
    const { openStore } = await import('../npm/lib/host.mjs');
    const root = mkdtempSync(join(tmpdir(), 'ft-capture-proof-'));
    const origin = 'https://cash-capture.test';
    const oldRoot = process.env.FT_CLI_STATE_DIR;
    const oldKey = process.env.FT_CLI_STORAGE_KEY;
    t.after(() => {
        if (oldRoot === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = oldRoot;
        if (oldKey === undefined) delete process.env.FT_CLI_STORAGE_KEY;
        else process.env.FT_CLI_STORAGE_KEY = oldKey;
        rmSync(root, { recursive: true, force: true });
    });
    const open = () => {
        process.env.FT_CLI_STATE_DIR = root;
        process.env.FT_CLI_STORAGE_KEY = Buffer.alloc(32, 15).toString('base64');
        return openStore(origin, true);
    };
    const slot = 'workspace.batch.file';
    const pieces = ['{"text":"', ('账😀' + String.fromCharCode(92, 92)).repeat(33000), '"}'];
    const chunks = () => {
        const iterator = pieces[Symbol.iterator]();
        return () => iterator.next().value ?? null;
    };
    let store = open();
    const summary = '{"file":"original"}';
    store.writeFusedCapture(slot, chunks, 0, 'r1', summary);
    store.close(true);

    store = open();
    assert.equal(store.readFusedPreparation(slot, 0, 'r1'), summary);
    assert.equal(store.readFusedPreparation(slot, 1, 'r1'), null);
    assert.equal(store.readFusedPreparation(slot, 0, 'r2'), null);
    assert.equal(store.readFusedPreparation('other.batch.file', 0, 'r1'), null);
    assert.equal(store.read(slot), pieces.join(''));
    store.write(slot, 'new generation');
    assert.equal(store.readFusedPreparation(slot, 0, 'r1'), null);
    store.close(false);

    const flip = name => {
        const peer = new DatabaseSync(join(root, 'client.sqlite'));
        const original = peer.prepare('SELECT payload FROM client_state WHERE slot = ?').get(name).payload;
        original[12] ^= 1;
        peer.prepare('UPDATE client_state SET payload = ? WHERE slot = ?').run(original, name);
        peer.close();
    };
    flip(slot + '.preparation');
    store = open();
    assert.equal(store.readFusedPreparation(slot, 0, 'r1'), null);
    assert.equal(store.read(slot), pieces.join(''));
    store.close(false);
    flip(slot + '.preparation');
    flip(slot);
    store = open();
    assert.equal(store.readFusedPreparation(slot, 0, 'r1'), null);
    assert.throws(() => store.read(slot));
    store.close(false);
    flip(slot);

    const { spawnSync } = require('node:child_process');
    const { pathToFileURL } = require('node:url');
    const host = pathToFileURL(join(__dirname, '../npm/lib/host.mjs')).href;
    const interrupted = spawnSync(process.execPath, ['--input-type=module', '--eval', `
        import {openStore} from ${JSON.stringify(host)};
        const store = openStore(${JSON.stringify(origin)},false);
        store.writeFusedCapture(${JSON.stringify(slot)},() => {let used=false; return () => used ? null :
            (used=true, '{"text":"new file"}');},0,'r1','{"file":"new"}');
        store.write('parent','new batch');
        process.kill(process.pid,'SIGKILL');
    `], {env:{...process.env,FT_CLI_STORAGE_KEY:Buffer.alloc(32,15).toString('base64')}, timeout:5000});
    assert.equal(interrupted.signal, 'SIGKILL', String(interrupted.stderr));
    store = open();
    assert.equal(store.readFusedPreparation(slot, 0, 'r1'), summary);
    assert.equal(store.read('parent'), null);
    assert.equal(store.read(slot), pieces.join(''));
    const run = StatementSync.prototype.run;
    StatementSync.prototype.run = function (...args) {
        if (args[1] === 'full.file.preparation') throw Object.assign(new Error('Sidecar storage full'), {errcode: 13});
        return run.apply(this, args);
    };
    try { store.writeFusedCapture('full.file', chunks, 0, 'r1', summary); }
    finally { StatementSync.prototype.run = run; }
    store.close(true);
    store = open();
    assert.equal(store.readFusedPreparation('full.file', 0, 'r1'), null);
    assert.equal(store.read('full.file'), pieces.join(''));
    store.close(true);
});
