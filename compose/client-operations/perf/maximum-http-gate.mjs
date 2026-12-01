import { matchingAccountRefresh } from './account-refresh-proof.mjs';
import { compatibleReadSections } from './import-request-routes.mjs';
import { requestLimits } from './http-budgets.mjs';
import { evaluateImportRequests } from './request-gate.mjs';

const expectation = (minimum, maximum, statuses = [200]) => ({ minimum, maximum, statuses });
const optional = expectation(0, Infinity);
const sessionReads = { session: optional, version: optional };
const committedReads = {
    receiptPage: expectation(1, Infinity),
    receiptRows: expectation(64, 64),
    receiptRelations: expectation(15, 15),
};

const flows = {
    prepare: { ...sessionReads, snapshotPage: expectation(1, Infinity), pdf: expectation(2, 2), xls: expectation(2, 2) },
    file: { ...sessionReads, pdf: expectation(3, 3) },
    account: { ...sessionReads, createAccount: expectation(1, 1, [201]), accountReceipt: expectation(1, 1) },
    review: { ...sessionReads, snapshotPage: expectation(1, Infinity) },
    confirm: { ...sessionReads, accountReceipt: expectation(0, Infinity, [200, 404]),
        submit: expectation(1, 1, [202]), status: expectation(1, Infinity, [200, 404]), ...committedReads },
    'confirm-no-wait': { ...sessionReads, submit: expectation(2, 2, [202]), status: expectation(0, Infinity, [200, 404]) },
    cancel: { ...sessionReads, cancel: { ...expectation(1, Infinity, [200, 202, 409]), concurrent: true },
        status: expectation(0, Infinity) },
    resume: { ...sessionReads, status: expectation(1, Infinity), receiptPage: expectation(1, Infinity),
        receiptRows: expectation(15, 15), receiptRelations: expectation(1, 1) },
    status: { ...sessionReads, status: { ...expectation(1, Infinity), concurrent: true } },
    result: { session: expectation(2, 2) },
    batches: { session: expectation(1, 1) },
    'cold-snapshot': { ...sessionReads, snapshotPage: expectation(1, Infinity) },
    revalidated: { ...sessionReads, version: expectation(1, Infinity) },
    'refreshed-snapshot': { ...sessionReads, changes: expectation(1, 1) },
};

function workloadRoute(flow, route) {
    if (route === 'changes') return 'account-refresh-changes';
    if (route === 'submit' && flow === 'confirm-no-wait') return 'submit-control';
    if (route === 'snapshotPage') return flow === 'prepare' || flow === 'review' ? 'snapshot-initial' : 'snapshot-populated';
    return route;
}

const coverageFor = (requirementsByFlow) => Object.fromEntries(Object.entries(requirementsByFlow).map(([flow, requirements]) => [
    flow, Object.fromEntries(Object.entries(requirements).map(([route, expected]) => [workloadRoute(flow, route), expected])),
]));

export function completeReadPageSequence(rows, sections) {
    if (rows.some(row => row.bundled)) return completeBundledSequence(rows, sections);
    return completeLegacyReadPageSequence(rows, sections);
}

function completeBundledSequence(rows, sections) {
    let ordinal = 0;
    let offset = 0;
    let fragmentOffset = 0;
    let sectionTotal;
    let recordBytes;
    const coordinatesMatch = (position, section) => position?.section === section && position.offset === offset &&
        position.fragmentOffset === fragmentOffset;
    for (const [index, row] of rows.entries()) {
        if (ordinal >= sections.length || row.bundled !== true ||
            !coordinatesMatch(row.page, index === 0 ? null : sections[ordinal]) ||
            !Array.isArray(row.pageChunks) || row.pageChunks.length < 1 || row.pageChunks.length > sections.length) return false;
        let previousSection;
        for (const segment of row.pageChunks) {
            if (ordinal >= sections.length || !coordinatesMatch(segment, sections[ordinal]) ||
                segment.section === previousSection) return false;
            previousSection = segment.section;
            const { total, rows: count, fragmentTotal, fragmentBytes } = segment;
            if (![total, count, fragmentTotal, fragmentBytes].every(value => Number.isSafeInteger(value) && value >= 0) ||
                count > 8192 || sectionTotal !== undefined && sectionTotal !== total || offset > total || (offset === total && total !== 0)) return false;
            sectionTotal = total;
            if (fragmentTotal === 0) {
                if (fragmentOffset !== 0 || recordBytes !== undefined || fragmentBytes !== 0 ||
                    count > total - offset || (count === 0 && total !== 0)) return false;
                offset += count;
            } else {
                if (count !== 0 || offset >= total || fragmentBytes === 0 || fragmentBytes > fragmentTotal - fragmentOffset ||
                    recordBytes !== undefined && recordBytes !== fragmentTotal) return false;
                fragmentOffset += fragmentBytes;
                recordBytes = fragmentTotal;
                if (fragmentOffset !== fragmentTotal) continue;
                fragmentOffset = 0;
                recordBytes = undefined;
                offset++;
            }
            if (offset === total) {
                ordinal++;
                offset = 0;
                sectionTotal = undefined;
            }
        }
    }
    return ordinal === sections.length;
}

function completeLegacyReadPageSequence(rows, sections) {
    let ordinal = 0;
    let previous;
    for (const [i, row] of rows.entries()) {
        const page = row.page;
        if (!page || !Number.isSafeInteger(page.offset) || page.offset < 0 ||
            !Number.isSafeInteger(page.fragmentOffset) || page.fragmentOffset < 0) return false;
        if (i === 0) {
            if (page.section !== null || page.offset !== 0 || page.fragmentOffset !== 0) return false;
        } else {
            if (page.section === null) return false;
            if (page.section === sections[ordinal]) {
                if (page.offset < previous.offset ||
                    (page.offset === previous.offset && page.fragmentOffset <= previous.fragmentOffset) ||
                    (page.offset > previous.offset && page.fragmentOffset !== 0)) return false;
            } else {
                if (page.section !== sections[ordinal + 1] || page.offset !== 0 || page.fragmentOffset !== 0) return false;
                ordinal++;
            }
        }
        previous = page;
    }
    return previous !== undefined && ordinal === sections.length - 1;
}

function requestEvidence(details, phase) {
    const errors = [];
    const requests = [];
    for (const run of details?.requestReports ?? []) {
        if (!Object.hasOwn(flows, run.flow) || run.started !== run.requests.length || run.errors.length) {
            errors.push(`${phase}/${run.label}: incomplete HTTP observations (${run.errors.join(', ')})`);
        }
        for (const [route, sections] of Object.entries(compatibleReadSections)) {
            const pages = run.requests.filter(row => row.route === route);
            if (pages.some(row => row.bundled !== true)) {
                errors.push(`${phase}/${run.label}: missing negotiated ${route} chunk evidence`);
            } else if (pages.length && !completeReadPageSequence(pages, sections)) {
                errors.push(`${phase}/${run.label}: incomplete or duplicate ${route} positions`);
            }
        }
        for (const [index, row] of run.requests.entries()) {
            if (row.sequence !== index + 1 || row.flow !== run.flow) {
                errors.push(`${phase}/${run.label}: mismatched HTTP request order`);
            }
            requests.push({ ...row, route: workloadRoute(run.flow, row.route), sequence: requests.length + 1 });
        }
    }
    return { errors, requests };
}

const sha256 = /^[a-f0-9]{64}$/;

function replayKey(row) {
    // Match poll state and the decoded load of each read window, including equally positioned bundles.
    const responseShape = row.route === 'status' || row.page ? row.responseDecodedBytes : null;
    return JSON.stringify([row.flow, row.route, row.status, row.concurrent, row.requestWireBytes,
        row.requestDecodedBytes, row.change ?? null, row.page ?? null, row.pageChunks ?? null, responseShape, row.responseSha256 ?? null]);
}

function requireCheckpointEvidence(details, replayDetails, verifiedRefresh) {
    const real = details?.ledgerReplay;
    const replay = replayDetails?.ledgerReplay;
    const faults = [];
    if (!real?.identity || !replay?.identity ||
        JSON.stringify(real.identity)!==JSON.stringify(replay.identity) ||
        !sha256.test(real.identity.workspaceHash ?? '') || !Number.isInteger(real.identity.port) ||
        real.identity.port<=1024 || real.identity.port>=65536 || real.identity.v2?.seq!=='2' || real.identity.v3?.seq!=='3' ||
        !sha256.test(real.identity.v2.epochHash ?? '') || !sha256.test(real.identity.v3.epochHash ?? '') ||
        real.identity.v2.epochHash!==real.identity.v3.epochHash)
        faults.push('Checkpoint scope, versions or epochs do not match');
    const fences = replay?.fences ?? [];
    const polls = replay?.polls ?? [];
    if (JSON.stringify(fences.map(row=>row.next))!==JSON.stringify(['v2','original','v3','original']) ||
        !fences.every(row=>Number.isInteger(row.workerPid) && row.workerPid>0 && Number.isInteger(row.ktorPid) &&
            row.ktorPid>0 && row.workerPid!==row.ktorPid && row.workerPid===fences[0].workerPid && row.ktorPid===fences[0].ktorPid &&
            Number.isInteger(row.port) && row.port>1024 && row.port<65536 && row.port===real?.identity?.port && row.ms>0) ||
        JSON.stringify(polls.map(row=>row.version))!==JSON.stringify(['v2','v3']) ||
        !polls.every(row=>row.workerPid===fences[0]?.workerPid &&
            Number.isSafeInteger(row.windowCount) && row.windowCount>=0 &&
            Number.isSafeInteger(row.afterCount) && row.afterCount>=0 &&
            (row.windowCount>0 ? row.afterCount===0 && row.waitMs===0
                : row.afterCount>0 && Number.isFinite(row.waitMs) && row.waitMs>0)))
        faults.push('Missing same-process replay fence or worker poll evidence');
    const cold = details => (details?.requestReports ?? []).filter(row => row.flow === 'cold-snapshot');
    const realCold = cold(details);
    const replayCold = cold(replayDetails);
    const a = realCold[0]?.requests.filter(row => row.route === 'snapshotPage') ?? [];
    const b = replayCold[0]?.requests.filter(row => row.route === 'snapshotPage') ?? [];
    if (realCold.length !== 1 || replayCold.length !== 1 || !a.length || a.length !== b.length || !a.every((page, index) =>
        sha256.test(page.responseSha256 ?? '') && replayKey(page) === replayKey(b[index])))
        faults.push('cold-snapshot: mismatched ordered decoded page identity');
    if (!verifiedRefresh)
        faults.push('refreshed-snapshot: mismatched authenticated account refresh');
    return faults;
}

export function evaluateMaximumHttpGate(details, replayDetails, http, exactCheckpoints = false) {
    const real = requestEvidence(details, 'real');
    const replay = requestEvidence(replayDetails, 'replay');
    const verifiedRefresh = exactCheckpoints && matchingAccountRefresh(details, replayDetails, details?.ledgerReplay?.identity);
    const collectionErrors = [...real.errors, ...replay.errors,
        ...(exactCheckpoints ? requireCheckpointEvidence(details, replayDetails, verifiedRefresh) : [])];
    if (details?.payloadProfile || replayDetails?.payloadProfile) {
        collectionErrors.push('Payload shape profiling runs separately from the performance gate');
    }
    if (details?.checks?.completed !== true || details?.checks?.controls?.cancelled !== true ||
        details?.checks?.controls?.recovered !== true) collectionErrors.push('Incomplete real import and controls');
    if (replayDetails?.checks?.completed !== true || replayDetails?.checks?.controls?.cancelled !== true ||
        replayDetails?.checks?.controls?.recovered !== true) collectionErrors.push('Incomplete isolated import and controls');
    if (JSON.stringify(details?.fixture) !== JSON.stringify(replayDetails?.fixture)) {
        collectionErrors.push('isolated replay used a different synthetic fixture');
    }
    function pagedPositions(rows) {
        return rows.filter(row => row.page).map(replayKey).sort();
    }
    if (JSON.stringify(pagedPositions(real.requests)) !== JSON.stringify(pagedPositions(replay.requests))) {
        collectionErrors.push('Real and isolated runs used different page positions or decoded sizes');
    }
    for (const row of [...real.requests, ...replay.requests]) {
        if (row.route === 'account-refresh-changes' && (!verifiedRefresh || row.flow !== 'refreshed-snapshot')) {
            collectionErrors.push(`${row.flow}: account changes lack an authenticated single-account refresh witness`);
            row.route = 'unclassified';
        }
    }
    const candidates = new Map();
    for (const row of replay.requests) {
        if (row.isolated === true && row.prewarmed === true) {
            const key = replayKey(row);
            const matches = candidates.get(key) ?? [];
            matches.push(row);
            candidates.set(key, matches);
        }
    }
    const matches = [];
    for (const original of real.requests) {
        const candidatesForRequest = candidates.get(replayKey(original));
        if (!candidatesForRequest?.length) continue;
        // Variable polling frequency can repeat the same route and state. Reuse its measured window
        // and preserve the replay sequence in the report.
        const replayed = original.route === 'status' ? candidatesForRequest.reduce((peak, row) =>
            row.peakServiceBytes > peak.peakServiceBytes ? row : peak) : candidatesForRequest.shift();
        matches.push({
            ...replayed, sequence: original.sequence, replaySequence: replayed.sequence,
            asserted: replayDetails.checks.completed === true,
        });
    }

    const result = evaluateImportRequests(requestLimits(http, flows, workloadRoute), coverageFor(flows), {
        requests: real.requests, replays: matches,
        rawReplays: replay.requests.map(row => ({ ...row, asserted: replayDetails?.checks.completed === true })),
        concurrentServicePeakBytes: details?.concurrentServicePeakBytes,
        concurrentSamplingMethod: details?.concurrentSamplingMethod,
    }, http.maxConcurrentServiceBytes);
    return {
        ...result, ok: result.ok && collectionErrors.length === 0, valid: result.valid && collectionErrors.length === 0,
        realCount: real.requests.length, replayCount: replay.requests.length,
        evaluatedReplaySequences: [...new Set(matches.map(({ replaySequence }) => replaySequence))],
        errors: [...collectionErrors, ...result.errors],
    };
}
