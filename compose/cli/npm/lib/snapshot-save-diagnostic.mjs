import { closeSync, openSync, readFileSync, readSync, writeFileSync } from 'node:fs';
import { PerformanceObserver } from 'node:perf_hooks';

const frameLimit = 64 * 1024 * 3;
const mode = process.env.FT_DIAGNOSTIC_SNAPSHOT_SAVE;
const path = process.env.FT_DIAGNOSTIC_SNAPSHOT_STREAM;

function readExact(fd, buffer) {
    for (let offset = 0; offset < buffer.length;) {
        const size = readSync(fd, buffer, offset, buffer.length - offset, null);
        if (size === 0) throw new Error('Truncated diagnostic stream');
        offset += size;
    }
}

export function* replaySnapshotText(filename) {
    const fd = openSync(filename, 'r');
    const header = Buffer.alloc(4);
    const buffer = Buffer.allocUnsafe(frameLimit);
    const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true });
    const detail = window && process.env.FT_DIAGNOSTIC_CASH_PHASES
        ? { frames: 0, payloadBytes: 0, readAndDecodeMs: 0 } : null;
    try {
        while (true) {
            const started = detail ? performance.now() : 0;
            readExact(fd, header);
            const size = header.readUInt32BE();
            if (size === 0) {
                if (detail) {
                    detail.readAndDecodeMs += performance.now() - started;
                    window.input = detail;
                }
                return;
            }
            if (size > frameLimit) throw new Error('Oversized diagnostic frame');
            const frame = buffer.subarray(0, size);
            readExact(fd, frame);
            const text = decoder.decode(frame);
            frame.fill(0);
            if (detail) {
                detail.frames++;
                detail.payloadBytes += size;
                detail.readAndDecodeMs += performance.now() - started;
            }
            yield text;
        }
    } finally {
        buffer.fill(0);
        closeSync(fd);
    }
}

export function* captureSnapshotText(filename, parts, onComplete = null) {
    const fd = openSync(filename, 'wx', 0o600);
    const header = Buffer.alloc(4);
    const cursor = parts[Symbol.iterator]();
    let frames = 0;
    let payloadBytes = 0;
    let generateAndSpoolMs = 0;
    try {
        while (true) {
            const started = performance.now();
            const next = cursor.next();
            if (next.done) {
                header.fill(0);
                writeFileSync(fd, header);
                generateAndSpoolMs += performance.now() - started;
                if (onComplete) onComplete({ frames, payloadBytes, generateAndSpoolMs });
                return;
            }
            const bytes = Buffer.from(next.value, 'utf8');
            if (bytes.length === 0 || bytes.length > frameLimit) throw new Error('Invalid diagnostic frame');
            header.writeUInt32BE(bytes.length);
            writeFileSync(fd, header);
            writeFileSync(fd, bytes);
            frames++;
            payloadBytes += bytes.length;
            bytes.fill(0);
            generateAndSpoolMs += performance.now() - started;
            yield next.value;
        }
    } finally {
        try { cursor.return?.(); }
        finally { closeSync(fd); }
    }
}

export function snapshotSaveText(generate, cursor) {
    if (mode === 'replay') return replaySnapshotText(path);
    const parts = generate(cursor);
    return mode === 'capture' ? captureSnapshotText(path, parts, (statistics) => {
        writeFileSync(process.env.FT_DIAGNOSTIC_SNAPSHOT_SAVE_WINDOW, JSON.stringify(statistics) + '\n', { mode: 0o600 });
    }) : parts;
}

function rssStatus() {
    const status = readFileSync('/proc/self/status', 'utf8');
    return Object.fromEntries(['VmRSS', 'VmHWM'].map((name) => {
        const kb = Number(new RegExp(`^${name}:\\s+(\\d+) kB$`, 'm').exec(status)?.[1]);
        if (!Number.isSafeInteger(kb) || kb <= 0) throw new Error('Missing diagnostic RSS');
        return [name, kb * 1024];
    }));
}

let window;
let observer;
const collections = [];

export function snapshotSaveMark(phase) {
    if (mode !== 'encode' && mode !== 'replay') return;
    if (phase === 'diagnostic_snapshot_save_begin') {
        if (window) throw new Error('Unexpected second snapshot save');
        observer = new PerformanceObserver((list) => collections.push(...list.getEntries()));
        observer.observe({ entryTypes: ['gc'] });
        writeFileSync('/proc/self/clear_refs', '5');
        const start = rssStatus();
        window = { start, startMs: performance.now() };
    }
    if (phase === 'snapshot_category_return') {
        if (!window || window.end) throw new Error('Missing snapshot save start');
        window.endMs = performance.now();
        window.end = rssStatus();
        process.once('beforeExit', () => {
            collections.push(...observer.takeRecords());
            observer.disconnect();
            const inWindow = collections.filter(({ startTime }) => startTime >= window.startMs && startTime <= window.endMs);
            writeFileSync(process.env.FT_DIAGNOSTIC_SNAPSHOT_SAVE_WINDOW, JSON.stringify({
                startRssBytes: window.start.VmRSS,
                resetPeakBytes: window.start.VmHWM,
                peakRssBytes: window.end.VmHWM,
                zeroQueryRssBytes: window.end.VmRSS,
                ms: window.endMs - window.startMs,
                input: window.input,
                naturalGc: inWindow.map(({ startTime, duration, detail }) => ({
                    offsetMs: startTime - window.startMs, durationMs: duration, kind: detail.kind,
                })),
            }) + '\n', { mode: 0o600 });
        });
    }
}
