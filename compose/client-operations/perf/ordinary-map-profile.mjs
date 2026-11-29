import assert from 'node:assert/strict';
import { writeFileSync } from 'node:fs';
import { Session } from 'node:inspector';
import { join } from 'node:path';

const stages = new Set(['read_files', 'prepare_sources', 'discover_relations', 'build_write_set', 'save_review']);

function createProfile() {
    assert.equal(process.env.FT_PERF_SELECT, 'import.map-accounts');
    assert.equal(process.env.FT_PERF_DIAGNOSTIC, '1');
    const artifacts = process.env.FT_PERF_ARTIFACTS;
    assert(artifacts);
    const session = new Session();
    const originalWrite = process.stderr.write;
    const observations = [];
    let started;
    function post(method, params) {
        let complete = false;
        let result;
        let failure;
        session.post(method, params, (error, value) => {
            complete = true;
            failure = error;
            result = value;
        });
        assert(complete, method + ' was not synchronous');
        if (failure) throw failure;
        return result;
    }
    return {
        begin() {
            assert.equal(started, undefined);
            session.connect();
            post('Profiler.enable');
            post('Profiler.setSamplingInterval', { interval: 1000 });
            started = performance.now();
            post('Profiler.start');
            process.stderr.write = function (chunk, ...args) {
                const prefix = 'ft import: ';
                if (typeof chunk === 'string' && chunk.startsWith(prefix)) {
                    const phase = chunk.slice(prefix.length).trim();
                    if (stages.has(phase)) observations.push({ phase, ms: performance.now() - started });
                }
                return originalWrite.call(this, chunk, ...args);
            };
        },
        end() {
            process.stderr.write = originalWrite;
            const elapsedMs = performance.now() - started;
            try {
                const { profile } = post('Profiler.stop');
                assert(profile.samples.length > 0 && profile.samples.length === profile.timeDeltas.length);
                writeFileSync(join(artifacts, 'ordinary-map-profile.json'), JSON.stringify({ elapsedMs, observations, profile }));
            } finally {
                session.disconnect();
            }
        },
    };
}

export const ordinaryMapProfile = process.env.FT_PERF_ORDINARY_MAP_PROFILE === '1' &&
    process.env.FT_PERF_SHARED_WORKER === '1' && process.env.FT_PERF_SHARED_GROUP === 'import' &&
    process.env.FT_PERF_SHARED_SECTION === 'operations' ? createProfile() : null;
