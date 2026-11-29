import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { performance } from 'node:perf_hooks';

const counters = ['anon', 'file', 'kernel', 'kernel_stack', 'pagetables', 'sock', 'shmem', 'slab'];

function read(path) {
    try {
        return readFileSync(path, 'utf8').trim();
    } catch {
        return null;
    }
}

function unsigned(text) {
    return /^\d+$/.test(text) && Number.isSafeInteger(Number(text)) ? Number(text) : null;
}

export function sampleServiceResidency(group, procRoot = '/proc') {
    const monotonicMs = performance.now();
    const currentBytes = unsigned(read(join(group, 'memory.current')));
    const memoryStat = read(join(group, 'memory.stat'));
    const stat = memoryStat === null ? null : new Map(memoryStat.split('\n').map(line => line.split(/\s+/)));
    const members = read(join(group, 'cgroup.procs'));
    const pids = members === null ? null : new Set(members.split(/\s+/).map(unsigned).filter(pid => pid > 0));
    const processes = pids === null ? null : [...pids].map(pid => {
        const status = read(join(procRoot, String(pid), 'status'));
        if (status === null) return { pid, role: null };
        const name = /^Name:\s+(\S+)/m.exec(status)?.[1];
        const parent = unsigned(/^PPid:\s+(\d+)/m.exec(status)?.[1]);
        const role = name !== 'java' ? (name ? 'other' : null)
            : parent === null ? null : pids.has(parent) ? 'java-child' : 'java-group-root';
        return { pid, role };
    });
    return {
        monotonicMs,
        currentBytes,
        statBytes: stat === null ? null : Object.fromEntries(counters.map(key => [key, unsigned(stat.get(key))])),
        processes,
    };
}

export function observeServiceResidency(label, flow, sample, observations) {
    const seen = new Set();
    return (sequence, route, page) => {
        const first = sequence === 1;
        const selectedPage = route === 'snapshotPage' &&
            ['cold-snapshot', 'refreshed-snapshot'].includes(flow) &&
            page?.offset === 0 && page.fragmentOffset === 0 &&
            [null, 'cash_transactions', 'cash_source_bindings', 'cash_entries'].includes(page.section);
        const selectedReceiptPage = route === 'receiptPage' && page?.offset === 0 && page.fragmentOffset === 0 &&
            [null, 'transactions', 'source_bindings', 'entries'].includes(page.section);
        const selectedRoute = ['submit', 'cancel', 'pdf', 'xls', 'receiptRelations', 'receiptRows'].includes(route) ||
            (route === 'version' && ['confirm', 'cold-snapshot', 'refreshed-snapshot'].includes(flow));
        const key = selectedPage || selectedReceiptPage ? `${route}:${page.section}` : route;
        if (!first && (!selectedPage && !selectedReceiptPage && !selectedRoute || seen.has(key))) return;
        seen.add(key);
        const entry = { label, flow, sequence, route, ...(page ? { page } : {}), before: sample(), after: null };
        observations.push(entry);
        return () => { entry.after ??= sample(); };
    };
}
