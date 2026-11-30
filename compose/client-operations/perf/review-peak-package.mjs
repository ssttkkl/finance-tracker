import assert from 'node:assert/strict';
import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

const directory = join(process.argv[2], 'lib');
const mark = (phase, bytes = 'null') => `globalThis.__ftReviewPeak?.('${phase}', ${bytes});`;

function patch(file, rules) {
    const path = join(directory, file);
    let source = readFileSync(path, 'utf8');
    for (const [anchor, replacement] of rules) {
        assert.equal(source.split(anchor).length, 2, `${file}: ${anchor}`);
        source = source.replace(anchor, replacement);
    }
    writeFileSync(path, source);
}
function around(anchor, before, after, bytes) {
    return [anchor, `${mark(before)} ${anchor} ${mark(after, bytes)}`];
}

patch('FinanceTracker-client-operations.mjs', [
    around('var body = prepared.canCommit_1 ? encodeCashImportRequest(request) : null;', 'typed', 'encoded', 'body?.length'),
    around('tmp$ret$2.stage_5rkkg9_k$(this.review5__1.reads_1, workspace);', 'before_display_stage', 'after_display_stage'),
    ["this._this__u8e3s4__1.progress_1('save_review');", `${mark('before_save')} this._this__u8e3s4__1.progress_1('save_review');`],
]);
const storage = [
    around("database.exec('SAVEPOINT review_display_publication');", 'before_publication', 'publication_started'),
    around("database.exec('RELEASE review_display_publication');", 'before_publication_release', 'publication_released'),
    around("writeState(slot, (key, aad) => sealFrozenImportBatch(key, aad, metadata, request, field));", 'before_inline_write', 'after_inline_write', 'request.length'),
    around("if (database.isTransaction) database.exec('COMMIT');", 'before_commit', 'after_commit'),
];
const host = readFileSync(join(directory, 'host.mjs'), 'utf8');
if (host.includes('writeFrozenImportBlocks(prefix, text)')) {
    storage.push(
        ['for (const textBlock of stateTextChunks(text)) {', `${mark('before_blocks')} for (const textBlock of stateTextChunks(text)) {`],
        ['writeState(prefix + blocks++, (dataKey, associated) => seal(dataKey, associated, value));',
            `writeState(prefix + blocks++, (dataKey, associated) => seal(dataKey, associated, value));
                if (blocks === 1) ${mark('after_first_block', 'bytes')}`],
        ["return { bytes, blocks, sha256: digest.digest('hex') };",
            `${mark('after_last_block', 'bytes')} return { bytes, blocks, sha256: digest.digest('hex') };`],
    );
    patch('ledger-cli.mjs', [
        ['checkFrozenRequest(this._this__u8e3s4__1, null, reference);', 'checkFrozenRequest(this._this__u8e3s4__1, null, reference); ' + mark('after_authentication')],
    ]);
}
patch('host.mjs', storage);
