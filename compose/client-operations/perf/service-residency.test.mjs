import { strict as assert } from 'node:assert';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { observeServiceResidency, sampleServiceResidency } from './service-residency.mjs';

test('keeps service and process counter gaps distinct from measured zero', () => {
    const root = mkdtempSync(join(tmpdir(), 'ft-service-residency-'));
    try {
        const proc = join(root, 'proc');
        mkdirSync(join(proc, '10'), { recursive: true });
        mkdirSync(join(proc, '11'));
        writeFileSync(join(root, 'memory.current'), '2048\n');
        writeFileSync(join(root, 'memory.stat'), 'anon 1024\nfile 0\n');
        writeFileSync(join(root, 'cgroup.procs'), '10\n11\n12\n');
        writeFileSync(join(proc, '10', 'status'), 'Name:\tjava\nPPid:\t3\n');
        writeFileSync(join(proc, '11', 'status'), 'Name:\tjava\nPPid:\t10\n');
        const recorded = sampleServiceResidency(root, proc);
        assert.equal(recorded.currentBytes, 2048);
        assert.equal(recorded.statBytes.anon, 1024);
        assert.equal(recorded.statBytes.file, 0);
        assert.equal(recorded.statBytes.kernel, null);
        assert.deepEqual(recorded.processes, [
            { pid: 10, role: 'java-group-root' }, { pid: 11, role: 'java-child' }, { pid: 12, role: null },
        ]);
        const absent = sampleServiceResidency(join(root, 'missing'), proc);
        assert.deepEqual([absent.currentBytes, absent.statBytes, absent.processes], [null, null, null]);
    } finally {
        rmSync(root, { recursive: true, force: true });
    }
});

test('samples representative requests at most once per edge outside repeated polling and page ranges', () => {
    let samples = 0;
    const rows = [];
    const begin = observeServiceResidency('40-cash-list', 'cold-snapshot', () => ++samples, rows);
    const session = begin(1, 'session');
    session();
    session();
    assert.equal(begin(2, 'status'), undefined);
    const section = 'cash_transactions';
    begin(3, 'snapshotPage', { section, offset: 0, fragmentOffset: 0 })();
    assert.equal(begin(4, 'snapshotPage', { section, offset: 3, fragmentOffset: 0 }), undefined);
    assert.deepEqual(rows.map(({ sequence, before, after }) => [sequence, before, after]), [[1, 1, 2], [3, 3, 4]]);
});
