import assert from 'node:assert/strict';
import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

const [benchmark] = process.argv.slice(2);
assert(benchmark);
const path = join(benchmark, 'regular-runtime.mjs');
const original = readFileSync(path, 'utf8');
const start = 'export function beginOperationMemory() {';
const stop = '    return recording.readPeakBytes();';
assert.equal(original.split(start).length, 2);
assert.equal(original.split(stop).length, 2);
const trace = `
import { Session as AllocationSession } from 'node:inspector';
let allocationSession;
function allocationCall(method, options) {
    let complete = false;
    let answer;
    let failure;
    allocationSession.post(method, options, (error, result) => {
        complete = true;
        failure = error;
        answer = result;
    });
    if (!complete) throw new Error(method + ' did not complete synchronously');
    if (failure) throw failure;
    return answer;
}
`;
const begin = `
    allocationSession = new AllocationSession();
    allocationSession.connect();
    allocationCall('HeapProfiler.startSampling', { samplingInterval: 65536,
        includeObjectsCollectedByMajorGC: true, includeObjectsCollectedByMinorGC: true });
`;
const end = `
    const peak = recording.readPeakBytes();
    try {
        const { profile } = allocationCall('HeapProfiler.stopSampling');
        if (!profile.samples.length) throw new Error('Empty V8 allocation sample');
        appendFileSync(join(process.env.FT_PERF_ARTIFACTS, 'allocation-profile.json'), JSON.stringify(profile) + '\\n');
    } finally {
        allocationSession.disconnect();
        allocationSession = undefined;
    }
    return peak;
`;
writeFileSync(path, trace + original.replace(start, start + begin).replace(stop, end));
