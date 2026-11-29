const assert = require('node:assert/strict');
const { test } = require('node:test');

test('canonical binding rows keep exact byte ranges when UTF-8 and escapes cross chunks', async () => {
    const { canonicalBindingRanges } = await import('../npm/lib/canonical-binding-ranges.mjs');
    const open = { id: '1', coverage: { nested: [{ string: '},[😀"\ud800\\', n: 0 }] } };
    const rows = [
        JSON.stringify(open).replace('"n":0', '"n":9.007199254740993e+23'),
        '{"id":"2","coverage":null}',
        JSON.stringify({ id: '3', coverage: { side: '来源😀'.repeat(31000), query: 'quoted " and \\' } }),
    ];
    const text = Buffer.from(rows.join(','));
    const scope = canonicalBindingRanges();
    const base = 91;
    const unicode = text.indexOf('😀');
    const slash = text.indexOf('\\"', unicode);
    assert.ok(unicode > 0 && slash > unicode);
    const boundaries = [5, unicode + 1, unicode + 3, slash + 1, slash + 2, 65536, 131072, text.length];
    let start = 0;
    for (const end of boundaries) {
        scope.accept(text.subarray(start, end), base + start);
        start = end;
    }
    const positions = scope.complete(rows.length);
    assert.equal(positions.length, 2 * rows.length);
    for (const [i, value] of rows.entries()) {
        const [start, end] = positions.slice(2 * i, 2 * i + 2);
        const actual = new TextDecoder('utf-8', { fatal: true }).decode(text.subarray(start - base, end - base));
        assert.equal(actual, value);
        assert.doesNotThrow(() => JSON.parse(value));
    }
});

test('range indices reject broken framing, a wrong row count, and use after discard', async () => {
    const { canonicalBindingRanges } = await import('../npm/lib/canonical-binding-ranges.mjs');
    for (const broken of ['{}x{}', '{[}', '{}{}', '[1]', '{"unfinished":"', '{},']) {
        const range = canonicalBindingRanges();
        assert.throws(() => { range.accept(Buffer.from(broken), 0); range.complete(1); }, /canonical binding range/);
    }
    const wrong = canonicalBindingRanges();
    wrong.accept(Buffer.from('{}'), 10);
    assert.throws(() => wrong.accept(Buffer.from(',{}'), 13), /canonical binding range/);
    assert.throws(() => wrong.complete(2), /canonical binding range/);
    const discarded = canonicalBindingRanges();
    discarded.accept(Buffer.from('{}'), 0);
    discarded.discard();
    assert.throws(() => discarded.complete(1), /canonical binding range/);
});
