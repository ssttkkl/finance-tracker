import { writeFileSync } from 'node:fs';
import { Session } from 'node:inspector/promises';
import { basename } from 'node:path';
import { constants, PerformanceObserver, performance } from 'node:perf_hooks';
import { setImmediate as nextTurn } from 'node:timers/promises';

const samplingInterval = 8192;
const settings = { samplingInterval, stackDepth: 64, includeObjectsCollectedByMajorGC: true,
    includeObjectsCollectedByMinorGC: true };
let active;

function describe(frame) {
    const file = basename(frame.url);
    const recognized = /^(FinanceTracker-[\w-]+|kotlin[^/]*|ledger-cli|host)\.mjs$/.test(file);
    const name = /^[\w$ .()<>/-]{1,128}$/.test(frame.functionName) ? frame.functionName : '(anonymous)';
    return { name, module: recognized ? file : (frame.url ? '(other)' : '(internal)'), line: frame.lineNumber + 1 };
}

function topWeights(profile) {
    const frames = new Map();
    const allocationPaths = [];
    const businessNodeIds = new Set();
    let businessBytes = 0;
    let otherBytes = 0;
    const boundary = /^(CashLedgerOperations|LocalCashLedgerQuery)(?:$|[_$])/;
    const probe = /^(traceCashPhase|memoryUsage|beginCashQueryAllocation|endCashQueryAllocation)(?:$|[_$])/;
    function visit(node, stack) {
        const leaf = describe(node.callFrame);
        const here = [...stack, leaf];
        for (const child of node.children) visit(child, here);
        if (!node.selfSize) return;
        const functionNames = here.map(({ name }) => name);
        if (!functionNames.some((name) => boundary.test(name)) || functionNames.some((name) => probe.test(name))) {
            otherBytes += node.selfSize;
            return;
        }
        businessNodeIds.add(node.id);
        businessBytes += node.selfSize;
        const unique = new Set();
        // Each node has its own exclusive allocation weight. Incl. views overlap across different frames.
        const keyOf = ({ name, module, line }) => JSON.stringify([name, module, line]);
        for (const frame of here) {
            const key = keyOf(frame);
            if (unique.has(key)) continue;
            unique.add(key);
            const row = frames.get(key) ?? { ...frame, selfBytes: 0, inclusiveBytes: 0 };
            row.inclusiveBytes += node.selfSize;
            frames.set(key, row);
        }
        frames.get(keyOf(leaf)).selfBytes += node.selfSize;
        allocationPaths.push({ estimatedBytes: node.selfSize, frames: here.slice(-24) });
    }
    visit(profile.head, []);
    const weights = [...frames.values()];
    return {
        businessBytes, otherBytes, samples: profile.samples.length,
        businessSamples: profile.samples.filter(({ nodeId }) => businessNodeIds.has(nodeId)).length,
        bySelf: weights.toSorted((a, b) => b.selfBytes - a.selfBytes).slice(0, 28),
        byInclusive: weights.toSorted((a, b) => b.inclusiveBytes - a.inclusiveBytes).slice(0, 36),
        allocationPaths: allocationPaths.sort((a, b) => b.estimatedBytes - a.estimatedBytes).slice(0, 50),
    };
}

export async function beginCashQueryAllocation() {
    if (active || process.env.GITHUB_ACTIONS !== 'true') throw new Error('Hosted allocation probe required');
    const session = new Session();
    session.connect();
    const entries = [];
    const observer = new PerformanceObserver((list) => entries.push(...list.getEntries()));
    observer.observe({ entryTypes: ['gc'] });
    await session.post('HeapProfiler.startSampling', settings);
    active = { session, observer, entries, before: process.memoryUsage(), start: performance.now() };
}

export async function endCashQueryAllocation() {
    const end = performance.now();
    const after = process.memoryUsage();
    const { start, before, session, observer, entries } = active;
    active = undefined;
    let gc;
    let profile;
    try {
        await nextTurn();
        entries.push(...observer.takeRecords());
        observer.disconnect();
        const kinds = new Map([[constants.NODE_PERFORMANCE_GC_MINOR, 'minor'],
            [constants.NODE_PERFORMANCE_GC_MAJOR, 'major'],
            [constants.NODE_PERFORMANCE_GC_INCREMENTAL, 'incremental'],
            [constants.NODE_PERFORMANCE_GC_WEAKCB, 'weak']]);
        gc = entries.filter(({ startTime }) => startTime >= start && startTime < end)
            .map(({ startTime, duration, detail }) => ({ atMs: startTime - start, duration, kind: kinds.get(detail.kind) ?? 'other' }));
        // V8 forces a full GC to export this profile. The measured window and observed GC list are already closed.
        ({ profile } = await session.post('HeapProfiler.stopSampling'));
    } finally {
        observer.disconnect();
        session.disconnect();
    }
    writeFileSync(process.env.FT_DIAGNOSTIC_QUERY_ALLOCATION, JSON.stringify({
        before, after, durationMs: end - start, naturalGc: gc, settings, exportForcesGc: true, ...topWeights(profile),
    }, null, 2));
}
