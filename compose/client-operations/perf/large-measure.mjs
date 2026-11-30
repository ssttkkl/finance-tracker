import { spawn } from 'node:child_process';
import { closeSync, existsSync, openSync, readFileSync, readlinkSync, writeSync } from 'node:fs';
import { basename, join } from 'node:path';
import { performance } from 'node:perf_hooks';
import { StringDecoder } from 'node:string_decoder';
import { sampleHostProcesses, samplePressure } from './large-telemetry.mjs';

const gnuFields = 'ft-process %M %e %U %S %F %R %W %c %w';

export function parsePeakRss(report, platform = process.platform) {
    const match = platform === 'darwin'
        ? report.match(/^\s*(\d+)\s+maximum resident set size\s*$/m)
        : report.match(/^ft-process (\d+) /m) ?? report.match(/^\s*(\d+)\s*$/);
    const bytes = Number(match?.[1]) * (platform === 'darwin' ? 1 : 1024);
    if (!Number.isSafeInteger(bytes) || bytes <= 0) throw new Error('missing peak RSS');
    return bytes;
}

export function parseProcessResources(report, platform = process.platform) {
    const rssBytes = parsePeakRss(report, platform);
    if (platform === 'darwin') {
        const [, elapsed, user, system] = report.match(/^\s*([\d.]+) real\s+([\d.]+) user\s+([\d.]+) sys\b/m) ?? [];
        const count = name => {
            const value = report.match(new RegExp(`^\\s*(\\d+)\\s+${name}\\s*$`, 'm'))?.[1];
            return value === undefined ? null : Number(value);
        };
        return {
            rssBytes, timerWallMs: seconds(elapsed), userCpuMs: seconds(user), systemCpuMs: seconds(system),
            majorFaults: count('page faults'), minorFaults: count('page reclaims'),
            swaps: count('swaps'), involuntaryContextSwitches: count('involuntary context switches'),
            voluntaryContextSwitches: count('voluntary context switches'),
        };
    }
    const values = report.match(/^ft-process [^\n]+/m)?.[0].trim().split(/\s+/).slice(1).map(Number);
    if (values?.length !== 9 || !values.every(value => Number.isFinite(value) && value >= 0)) {
        throw new Error('missing GNU process resource metrics');
    }
    const [, elapsed, user, system, major, minor, swaps, involuntary, voluntary] = values;
    return {
        rssBytes, timerWallMs: seconds(elapsed), userCpuMs: seconds(user), systemCpuMs: seconds(system),
        majorFaults: major, minorFaults: minor, swaps,
        involuntaryContextSwitches: involuntary, voluntaryContextSwitches: voluntary,
    };
}

function seconds(value) {
    return value === undefined ? null : Number(value) * 1000;
}

export function sampleTimedNodeMemory(timerPid, procRoot = '/proc') {
    if (!Number.isSafeInteger(timerPid) || timerPid < 1) return null;
    const statusOf = pid => readFileSync(join(procRoot, String(pid), 'status'), 'utf8');
    const nameOf = status => /^Name:[ \t]+(\S+)[ \t]*$/m.exec(status)?.[1];
    function executable(pid) {
        try {
            return basename(readlinkSync(join(procRoot, String(pid), 'exe')));
        } catch {
            return null;
        }
    }
    function onlyChild(parent) {
        const children = readFileSync(join(procRoot, String(parent), 'task', String(parent), 'children'), 'utf8').trim();
        if (!/^[1-9]\d*$/.test(children)) return null;
        const pid = Number(children);
        if (!Number.isSafeInteger(pid)) return null;
        const status = statusOf(pid);
        return Number(/^PPid:[ \t]+(\d+)[ \t]*$/m.exec(status)?.[1]) === parent ? { pid, status } : null;
    }
    function isNode(child) {
        return ['node', 'node-MainThread'].includes(nameOf(child.status)) || executable(child.pid) === 'node';
    }
    try {
        if (executable(timerPid) !== 'time' && nameOf(statusOf(timerPid)) !== 'time') return null;
        let child = onlyChild(timerPid);
        if (child === null) return null;
        if (!isNode(child)) {
            const wrappers = ['sh', 'dash', 'bash', 'env', 'ft', 'ft.cjs'];
            if (!wrappers.includes(nameOf(child.status)) && !wrappers.includes(executable(child.pid))) return null;
            child = onlyChild(child.pid);
            if (child === null || !isNode(child)) return null;
        }
        const bytes = name => {
            const value = Number(new RegExp(`^${name}:[ \\t]+(\\d+)[ \\t]+kB[ \\t]*$`, 'm').exec(child.status)?.[1]) * 1024;
            return Number.isSafeInteger(value) ? value : null;
        };
        return { pid: child.pid, rssBytes: bytes('VmRSS'), peakRssBytes: bytes('VmHWM') };
    } catch {
        return null;
    }
}

/** Measure the installed client only. Diagnostic timestamps use the same clock as the TLS proxy. */
export async function measureCommand(bin, args, { env, input, timeoutMs, outputDir, label, collectGc = false, collectLiveMemory = false, observeNodePhase }) {
    const platform = process.platform;
    if (platform !== 'linux' && platform !== 'darwin') throw new Error('Unsupported process measurement platform');
    const stdoutPath = join(outputDir, label + '.json');
    const stderrPath = join(outputDir, label + '.log');
    const reportPath = join(outputDir, label + '.time');
    const gcPath = join(outputDir, label + '.gc.json');
    const stdout = openSync(stdoutPath, 'wx');
    const stderr = openSync(stderrPath, 'wx');
    const phases = [];
    const before = { ...samplePressure(), ...(collectGc ? { processes: sampleHostProcesses() } : {}) };
    let timer;
    let timedOut = false;
    let childResult;
    const startedAt = new Date().toISOString();
    const start = performance.now();
    try {
        const timeOptions = platform === 'darwin' ? ['-l'] : ['-f', gnuFields, '-o', reportPath];
        const liveMemoryPath = join(outputDir, label + '.live-memory.jsonl');
        const probeOptions = [
            ...(collectGc ? [`--import=${new URL('./large-gc-observer.mjs', import.meta.url).href}`] : []),
            ...(collectLiveMemory ? [`--import=${new URL('./live-memory-probe.mjs', import.meta.url).href}`] : []),
            ...(collectLiveMemory && env.FT_PERF_LIVE_MEMORY_FORCE_GC === '1' ? ['--expose-gc'] : []),
        ];
        const probeEnv = probeOptions.length ? {
            NODE_OPTIONS: [env.NODE_OPTIONS, ...probeOptions].filter(Boolean).join(' '),
            ...(collectGc ? { FT_PERF_GC_EVIDENCE: gcPath } : {}),
            ...(collectLiveMemory ? { FT_PERF_LIVE_MEMORY_FILE: liveMemoryPath } : {}),
        } : {};
        const child = spawn('/usr/bin/time', [...timeOptions, bin, ...args], {
            env: { ...env, LC_ALL: 'C', ...probeEnv }, detached: true, stdio: ['pipe', stdout, 'pipe'],
        });
        const decoder = new StringDecoder('utf8');
        let pending = '';
        child.stderr.on('data', (chunk) => {
            writeSync(stderr, chunk);
            const lines = (pending + decoder.write(chunk)).split('\n');
            pending = lines.pop();
            for (const line of lines) {
                const phase = /^ft import: ([a-z_]+)$/.exec(line)?.[1];
                if (phase) {
                    const elapsedMs = performance.now() - start;
                    phases.push({ phase, elapsedMs, pressure: samplePressure() });
                    if (observeNodePhase && platform === 'linux' && ['submit_write_set', 'check_receipt', 'read_result'].includes(phase)) {
                        const sampledAtMs = performance.now() - start;
                        observeNodePhase({ phase, elapsedMs, sampledAtMs, node: sampleTimedNodeMemory(child.pid) });
                    }
                }
            }
        });
        timer = setTimeout(() => {
            timedOut = true;
            if (child.pid == null) return;
            try {
                process.kill(-child.pid, 'SIGKILL');
            } catch (error) {
                if (error.code !== 'ESRCH') throw error;
            }
        }, timeoutMs);
        child.stdin.on('error', () => { /* Exit status records a failed child. */ });
        child.stdin.end(input);
        childResult = await new Promise((resolve, reject) => {
            child.once('error', reject);
            child.once('close', (code, signal) => resolve({ code, signal, ms: performance.now() - start }));
        });
    } finally {
        clearTimeout(timer);
        closeSync(stdout);
        closeSync(stderr);
    }
    const endedAt = new Date().toISOString();
    const after = { ...samplePressure(), ...(collectGc ? { processes: sampleHostProcesses() } : {}) };
    const diagnostics = readFileSync(stderrPath, 'utf8');
    const stdoutText = readFileSync(stdoutPath, 'utf8');
    const report = platform === 'darwin' ? diagnostics : existsSync(reportPath) ? readFileSync(reportPath, 'utf8') : '';
    const measurement = { label, startedAt, endedAt, before, after, phases, timedOut, ...childResult };
    const checkpointReads = diagnostics.split('\n')
        .filter(line => line.startsWith('ft checkpoint read: '))
        .map(line => JSON.parse(line.slice('ft checkpoint read: '.length)));
    if (checkpointReads.length) measurement.checkpointReads = checkpointReads;
    const systemError = /^ft: system_error \(([A-Za-z][A-Za-z0-9_]{0,79})\)$/m.exec(diagnostics);
    if (systemError) measurement.systemErrorClass = systemError[1];
    if (collectLiveMemory) measurement.liveMemoryFile = label + '.live-memory.jsonl';
    if (collectGc) {
        measurement.gc = existsSync(gcPath)
            ? JSON.parse(readFileSync(gcPath, 'utf8'))
            : { available: false };
    }
    try {
        Object.assign(measurement, parseProcessResources(report, platform));
    } catch (error) {
        measurement.resourceError = error.message;
    }
    try {
        if (timedOut) throw new Error(`${label} timed out after ${timeoutMs} ms`);
        if (childResult.code !== 0 || childResult.signal !== null) {
            let cliCode;
            try {
                const code = JSON.parse(stdoutText)?.error?.code;
                if (typeof code === 'string' && /^[a-z][a-z0-9_]{0,79}$/.test(code)) cliCode = code;
            } catch {
                // The subprocess may exit without a JSON envelope.
            }
            throw new Error(`${label} failed (code=${childResult.code}, signal=${childResult.signal})` +
                (cliCode ? `: ${cliCode}` : ''));
        }
        if (measurement.resourceError) throw new Error(measurement.resourceError);
        let value;
        try {
            value = JSON.parse(stdoutText);
        } catch (cause) {
            throw new Error(`${label} produced invalid or missing JSON`, { cause });
        }
        return { value, ms: childResult.ms, rssBytes: measurement.rssBytes, label, stdoutPath, process: measurement };
    } catch (error) {
        error.measurement = measurement;
        throw error;
    }
}
