import assert from 'node:assert/strict';
import { readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

const [benchmark] = process.argv.slice(2);
assert(benchmark, 'Expected staged shared benchmark directory');
const domain = readdirSync(benchmark).filter(name => name.endsWith('business-domain.mjs'));
assert.equal(domain.length, 1);
const path = join(benchmark, domain[0]);
const source = readFileSync(path, 'utf8');
const digest = /function sourceIdentityDigest\([^)]*\) \{/g;
assert.equal([...source.matchAll(digest)].length, 1);
const getters = [...source.matchAll(/protoOf\(SourceOccurrence\)\.(get_(occurrenceKey|fileScopeKey|providerIdentity)_\w+_k\$) = function \(\) \{/g)];
assert.equal(getters.length, 3);
const replacements = getters.map(([, property, field]) => `
{
    const getter = SourceOccurrence.prototype[${JSON.stringify(property)}];
    SourceOccurrence.prototype[${JSON.stringify(property)}] = function () {
        const counters = globalThis.ftOrdinarySourceIdentityCounters;
        if (!counters) return getter.call(this);
        const prior = counters.active;
        counters.active = ${JSON.stringify(field)};
        try {
            const value = getter.call(this);
            if (value != null) counters.observe(counters.active, this, value);
            return value;
        } finally {
            counters.active = prior;
        }
    };
}
`);
writeFileSync(path, source.replace(digest, match => match + '\n    globalThis.ftOrdinarySourceIdentityCounters?.computed();') +
    replacements.join('\n'));

const runtimePath = join(benchmark, 'regular-runtime.mjs');
const runtime = readFileSync(runtimePath, 'utf8');
const begin = 'export function beginOperationMemory() {';
const end = '    return recording.readPeakBytes();';
assert.equal(runtime.split(begin).length, 2);
assert.equal(runtime.split(end).length, 2);
writeFileSync(runtimePath, runtime.replace(begin, begin + `
    const metrics = {};
    globalThis.ftOrdinarySourceIdentityCounters = {
        active: null,
        observe(field, receiver, value) {
            const metric = metrics[field] ??= { reads: 0, computations: 0, receivers: 0, objects: new WeakSet(), values: new Set() };
            metric.reads++;
            if (!metric.objects.has(receiver)) {
                metric.receivers++;
                metric.objects.add(receiver);
            }
            metric.values.add(value);
        },
        computed() {
            if (this.active) {
                const metric = metrics[this.active] ??= { reads: 0, computations: 0, receivers: 0, objects: new WeakSet(), values: new Set() };
                metric.computations++;
            }
        },
        finish() {
            return Object.fromEntries(Object.entries(metrics).map(([field, { reads, computations, receivers, values }]) =>
                [field, { reads, computations, receivers, distinctValues: values.size }]));
        },
    };
`).replace(end, `
    const peak = recording.readPeakBytes();
    const report = globalThis.ftOrdinarySourceIdentityCounters.finish();
    delete globalThis.ftOrdinarySourceIdentityCounters;
    appendFileSync(join(process.env.FT_PERF_ARTIFACTS, 'source-identity-counts.jsonl'), JSON.stringify(report) + '\\n');
    return peak;
`));
