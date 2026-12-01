import { spawn } from 'node:child_process';
import { appendFileSync, readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { createInterface } from 'node:readline';
import { once } from 'node:events';

export function confirmResidency(directory, java, service, worker) {
    const group = join(process.env.FT_PERF_CGROUP_PARENT, 'ktor-' + process.pid);
    const read = path => readFileSync(path, 'utf8').trim();
    const write = (name, values) => appendFileSync(join(directory, name + '.jsonl'),
        JSON.stringify({ monotonicMs: performance.now(), utc: new Date().toISOString(), ...values }) + '\n');
    const metrics = (path, separator, scale = 1) => Object.fromEntries(read(path).split('\n').flatMap(line => {
        const [key, value] = line.split(separator, 2);
        return /^[0-9]+$/.test(value ?? '') ? [[key, Number(value) * scale]] : [];
    }));
    const sample = () => write('confirm-cgroup', {
        current: Number(read(join(group, 'memory.current'))),
        stat: metrics(join(group, 'memory.stat'), ' '),
        members: read(join(group, 'cgroup.procs')).split(/\s+/).map(Number),
    });
    let smapsFailure;
    const sampleProcess = () => {
        if (smapsFailure) return;
        try {
            write('confirm-smaps', metrics('/proc/' + service.pid + '/smaps_rollup', /:\s+|\s+kB/, 1024));
        } catch (error) {
            smapsFailure = error.code;
            write('confirm-smaps', { error: smapsFailure });
        }
    };
    write('confirm-boundaries', { event: 'start', service: service.pid, worker: worker.pid,
        controllerGroup: read('/proc/self/cgroup'), serviceGroup: read('/proc/' + service.pid + '/cgroup'),
        workerGroup: read('/proc/' + worker.pid + '/cgroup'), cgroupIntervalMs: 25,
        smapsIntervalMs: 500, jstatIntervalMs: 200 });
    sample();
    sampleProcess();
    const cgroupTimer = setInterval(sample, 25);
    const smapsTimer = setInterval(sampleProcess, 500);
    const child = spawn(join(dirname(java), 'jstat'), ['-gc', '-t', String(service.pid), '200'], {
        stdio: ['ignore', 'pipe', 'pipe'],
    });
    child.on('error', error => write('confirm-perfdata', { error: error.code }));
    for (const stream of [child.stdout, child.stderr]) {
        createInterface({ input: stream }).on('line', line => write('confirm-perfdata', {
            stream: stream === child.stdout ? 'stdout' : 'stderr', line,
        }));
    }
    return async () => {
        clearInterval(cgroupTimer);
        clearInterval(smapsTimer);
        sample();
        sampleProcess();
        write('confirm-boundaries', { event: 'end' });
        if (child.exitCode === null && child.signalCode === null && child.pid) {
            const exited = once(child, 'exit');
            child.kill();
            await exited;
        }
    };
}
