import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { appendFileSync, existsSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { setTimeout as pause } from 'node:timers/promises';

export function startKtorResidency({ java, jar, pid, evidenceDir, group }) {
    assert.ok(process.platform === 'linux' && Number.isSafeInteger(pid) && pid > 0);
    const timeline = join(evidenceDir, 'ktor-residency-boundaries.jsonl');
    const runtime = join(evidenceDir, 'ktor-residency-jvm.jsonl');
    const proc = join('/proc', String(pid));
    assert.equal(readFileSync(join(proc, 'comm'), 'utf8').trim(), 'java');
    assert.ok(readFileSync(join(group, 'cgroup.procs'), 'utf8').split(/\s+/).includes(String(pid)));
    const values = (path, names, separator, scale = 1) => {
        const rows = readFileSync(path, 'utf8').split('\n');
        return Object.fromEntries(names.map(name => {
            const field = rows.find(line => line.startsWith(name + separator));
            const number = field ? Number.parseInt(field.slice(name.length + 1).trim(), 10) : NaN;
            return [name, Number.isFinite(number) ? number * scale : null];
        }));
    };
    const procFields = () => ({
        ...values(join(proc, 'status'), ['VmRSS', 'RssAnon', 'RssFile'], ':', 1024),
        ...values(join(proc, 'status'), ['Threads'], ':'),
        ...values(join(group, 'memory.stat'), ['anon', 'file', 'kernel', 'sock', 'slab'], ' '),
        groupCurrent: Number(readFileSync(join(group, 'memory.current'), 'utf8')),
    });
    const mark = (event, extra) => {
        appendFileSync(timeline, JSON.stringify({ event, epochMs: Date.now(), pid, ...procFields(), ...extra }) + '\n');
    };
    mark('before_attach', {
        ...values(join(proc, 'smaps_rollup'), ['Pss_Anon', 'Pss_File', 'Private_Dirty'], ':', 1024),
        memoryMax: readFileSync(join(group, 'memory.max'), 'utf8').trim(),
        memoryHigh: readFileSync(join(group, 'memory.high'), 'utf8').trim(),
    });
    execFileSync(java, ['-cp', jar, 'KtorResidency', String(pid), jar, runtime], {
        encoding: 'utf8', stdio: 'pipe', timeout: 20_000,
    });
    assert.ok(existsSync(runtime), 'Local attach did not produce JVM scalars');
    mark('after_attach');
    const routes = new Set(['submit', 'status', 'session', 'receiptPage', 'receiptRows', 'receiptRelations', 'snapshotPage', 'version']);
    const request = (flow, route, ordinal) => {
        if (!routes.has(route) || (!flow || !['confirm-no-wait', 'resume', 'residency-small'].includes(flow))) return;
        if (route === 'status' && ordinal !== 2 && ordinal % 10 !== 0) return;
        if (route === 'receiptRows' && ordinal % 5 !== 0) return;
        mark('request', { flow, route, ordinal });
        return status => mark('response_end', { flow, route, ordinal, status });
    };
    return {
        request,
        fixtureReady() { mark('fixture_ready'); },
        async finish() {
            mark('sequence_complete');
            await pause(2500);
            mark('settled', values(join(proc, 'smaps_rollup'), ['Pss_Anon', 'Pss_File', 'Private_Dirty'], ':', 1024));
            const records = readFileSync(runtime, 'utf8').split('\n').slice(0, -1).map(line => JSON.parse(line));
            assert.equal(records[0].pid, pid);
            assert.ok(records.filter(line => line.event === 'sample').length >= 5);
        },
    };
}
