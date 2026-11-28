import assert from 'node:assert/strict';
import { DatabaseSync } from 'node:sqlite';

const [file, mode] = process.argv.slice(2);
assert(file && ['length', 'slice'].includes(mode));
const db = new DatabaseSync(file, { readOnly: true });
try {
    const length = db.prepare('SELECT length(payload) AS size FROM client_state WHERE length(slot) = 64').get().size;
    if (mode === 'length') process.stdout.write(JSON.stringify({ length }));
    else {
        const statement = 'SELECT substr(payload, 1, ?) AS chunk FROM client_state WHERE length(slot) = 64';
        const before = process.memoryUsage.rss();
        const chunk = db.prepare(statement).get(256 * 1024).chunk;
        const after = process.memoryUsage.rss();
        assert.equal(chunk.byteLength, 256 * 1024);
        const columnFlags = db.prepare('EXPLAIN ' + statement).all(256 * 1024)
            .filter(row => row.opcode === 'Column').map(({ p5 }) => p5);
        process.stdout.write(JSON.stringify({ length, returned: chunk.byteLength, before, after, columnFlags }));
    }
} finally { db.close(); }
