import { strict as assert } from 'node:assert';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { compatibleReadSections, readPageCoordinates, readPageChunks } from './import-request-routes.mjs';
import { requestLimits } from './http-budgets.mjs';
import { evaluateImportRequests } from './request-gate.mjs';
import { completeReadPageSequence, evaluateMaximumHttpGate } from './maximum-http-gate.mjs';

const position = (section, offset = 0, fragmentOffset = 0) => ({ page: { section, offset, fragmentOffset } });

test('missing sections, duplicate positions and repeated first pages cannot stand in for all requests', () => {
    for (const sections of Object.values(compatibleReadSections)) {
        const exact = sections.map((section, index) => position(index === 0 ? null : section));
        assert.ok(completeReadPageSequence(exact, sections));
        assert.ok(completeReadPageSequence([exact[0], position(sections[0], 1024), ...exact.slice(1)], sections));
        assert.ok(completeReadPageSequence([exact[0], position(sections[0], 0, 32), ...exact.slice(1)], sections));
        assert.equal(completeReadPageSequence(exact.map(() => position(null)), sections), false);
        assert.equal(completeReadPageSequence([exact[0], exact[1], ...exact.slice(1)], sections), false);
        assert.equal(completeReadPageSequence(exact.filter((_, i) => i !== 2), sections), false);
        assert.equal(completeReadPageSequence(exact.slice(0, -1), sections), false);
    }
});

test('evidence does not copy arbitrary fields or pins into page positions', () => {
    const url = new URL('http://loopback.test/page?section=private_identifier&workspace_id=secret&receipt_id=real-key&offset=0x10');
    const page = readPageCoordinates('receiptPage', url);
    assert.deepEqual(page, { section: 'invalid', offset: -1, fragmentOffset: 0 });
    assert.equal(readPageCoordinates('status', url), undefined);
});

const chunk = (section, offset, total, rows, fragmentOffset = 0, fragmentTotal = 0, fragmentBytes = 0) =>
    ({ section, offset, fragmentOffset, total, rows, fragmentTotal, fragmentBytes });
const bundle = (section, chunks, offset = 0, fragmentOffset = 0) =>
    ({ ...position(section, offset, fragmentOffset), bundled: true, pageChunks: chunks });

test('a request can cover several sections and the next request must match its last segment', () => {
    const sections = ['first', 'second', 'third'];
    const first = bundle(null, [chunk('first', 0, 2, 2), chunk('second', 0, 3, 1)]);
    const second = bundle('second', [chunk('second', 1, 3, 2), chunk('third', 0, 0, 0)], 1);
    assert.ok(completeReadPageSequence([first, second], sections));
    assert.equal(completeReadPageSequence([first], sections), false);
    assert.equal(completeReadPageSequence([first, { ...second, pageChunks: [] }], sections), false);
    assert.equal(completeReadPageSequence([first, { ...second, pageChunks: second.pageChunks.slice(1) }], sections), false);
    assert.equal(completeReadPageSequence([first, bundle('second', second.pageChunks, 2)], sections), false);
    assert.equal(completeReadPageSequence([first, bundle('second', [chunk('second', 1, 2, 1), second.pageChunks[1]], 1)], sections), false);
    assert.equal(completeReadPageSequence([first, bundle('second', [second.pageChunks[0], ...second.pageChunks], 1)], sections), false);
    assert.equal(completeReadPageSequence([first, { ...second, bundled: false }], sections), false);
});

test('returning fragments in several requests must finish one exact record and every section', () => {
    const sections = ['first', 'second'];
    const first = bundle(null, [chunk('first', 0, 1, 0, 0, 12, 8)]);
    const second = bundle('first', [chunk('first', 0, 1, 0, 8, 12, 4), chunk('second', 0, 0, 0)], 0, 8);
    assert.ok(completeReadPageSequence([first, second], sections));
    assert.equal(completeReadPageSequence([first, bundle('first', second.pageChunks, 0, 9)], sections), false);
    assert.equal(completeReadPageSequence([first, bundle('first', [chunk('first', 0, 1, 0, 8, 13, 5), second.pageChunks[1]], 0, 8)], sections), false);
});

test('unbundled positions alone cannot pass the current installed client and service gate', () => {
    const sections = compatibleReadSections.snapshotPage;
    const requests = sections.map((section, index) => ({
        ...position(index === 0 ? null : section), route: 'snapshotPage', sequence: index + 1, flow: 'cold-snapshot',
    }));
    assert.ok(completeReadPageSequence(requests, sections));
    const details = { fixture: {}, checks: { completed: true, controls: { recovered: true, cancelled: true } },
        requestReports: [{ label: 'cash-list', flow: 'cold-snapshot', started: requests.length, requests, errors: [] }] };
    const { http } = JSON.parse(readFileSync(new URL('./budgets.json', import.meta.url)));
    const evaluated = evaluateMaximumHttpGate(details, details, http);
    assert.equal(evaluated.ok, false);
    assert.ok(evaluated.errors.includes('real/cash-list: missing negotiated snapshotPage chunk evidence'));
    assert.ok(evaluated.errors.includes('replay/cash-list: missing negotiated snapshotPage chunk evidence'));
});

test('page witness retains only known collection names and bounded numbers', () => {
    assert.deepEqual(readPageChunks('receiptPage', 'header:0:0:1:1:0:0,transactions:0:0:2:2:0:0'),
        [chunk('header', 0, 1, 1), chunk('transactions', 0, 2, 2)]);
    assert.throws(() => readPageChunks('receiptPage', 'not-a-private-id:0:0:1:1:0:0'), /invalid read page chunks/);
    assert.throws(() => readPageChunks('receiptPage', 'header:01:0:1:1:0:0'), /invalid read page chunks/);
    assert.throws(() => readPageChunks('receiptPage', 'header:2147483648:0:1:1:0:0'), /invalid read page chunks/);
    assert.throws(() => readPageChunks('receiptPage', undefined), /missing read page chunks/);
});

test('smaller isolated decoded bodies cannot substantiate the same real chunk positions', () => {
    const sections = compatibleReadSections.snapshotPage;
    const request = { ...bundle(null, sections.map(section => chunk(section, 0, 0, 0))),
        route: 'snapshotPage', sequence: 1, flow: 'cold-snapshot', status: 200, responseDecodedBytes: 200_000 };
    const evidence = (row) => ({
        fixture: {},
        checks: { completed: true, controls: { recovered: true, cancelled: true } },
        requestReports: [{ label: 'cash-list', flow: 'cold-snapshot', started: 1, requests: [row], errors: [] }],
    });
    const { http } = JSON.parse(readFileSync(new URL('./budgets.json', import.meta.url)));
    const result = evaluateMaximumHttpGate(evidence(request), evidence({ ...request, responseDecodedBytes: 20_000 }), http);
    assert.equal(result.ok, false);
    assert.ok(result.errors.includes('Real and isolated runs used different page positions or decoded sizes'));
});

test('committed checkpoint replays require ordered exact decoded health and keep raw red windows', () => {
    const makeReport = isolated => {
        const refresh = {base:'c'.repeat(64),target:'d'.repeat(64),accountIdHash:'e'.repeat(64),firstPage:'f'.repeat(64)};
        const identity = {workspaceHash:'a'.repeat(64),port:20000,refresh,
            v2:{seq:'2',epochHash:'b'.repeat(64),authority:refresh.base},
            v3:{seq:'3',epochHash:'b'.repeat(64),authority:refresh.target}};
        const fences = isolated ? ['v2','original','v3','original'].map(next=>
            ({next,workerPid:12,ktorPid:10,port:20000,ms:80})) : [];
        const polls = isolated ? [
            {version:'v2',workerPid:12,windowCount:3,afterCount:0,waitMs:0},
            {version:'v3',workerPid:12,windowCount:0,afterCount:1,waitMs:81},
        ] : [];
        return {
            fixture:{}, checks:{completed:true,refresh,controls:{recovered:true,cancelled:true}},
            ledgerReplay:{identity,fences,polls},
            requestReports:['cold-snapshot','refreshed-snapshot'].map((flow,index)=>{
                const measured = {
                    sequence:1, flow, route:'snapshotPage', status:200, serverMs:20, clientMs:22, concurrent:false,
                    requestWireBytes:0, requestDecodedBytes:0, responseWireBytes:1024,responseDecodedBytes:2048,
                    responseSha256:(index===0?'a':'b').repeat(64),
                    ...(isolated ? {
                        isolated:true,prewarmed:true,method:'linux-cgroup-v2-memory-peak',
                        baselineServiceBytes:542_000_000,peakServiceBytes:678_723_584,
                    } : {}),
                };
                return {flow,label:flow,started:1,errors:[],requests:[
                    index === 0 ? {...measured,...bundle(null,compatibleReadSections.snapshotPage.map(section=>chunk(section,0,0,0)))} :
                        {...measured,route:'changes',change:{workspaceHash:identity.workspaceHash,base:'2',target:'3',epochHash:identity.v2.epochHash},
                            accountPatch:{accountIdHash:refresh.accountIdHash,accountHash:'a'.repeat(64),rules:'fixture-rules',position:0}},
                ]};
            }),
        };
    };
    const {http} = JSON.parse(readFileSync(new URL('./budgets.json', import.meta.url)));
    const real = makeReport(false);
    const replay = makeReport(true);
    const exact = () => evaluateMaximumHttpGate(real,replay,http,true);
    const initial = exact();
    assert.equal(initial.ok,false);
    assert.ok(initial.errors.some(error=>error.includes('peakServiceBytes 678723584 exceeds 536870912')));
    assert.ok(!initial.errors.some(error=>error.includes('mismatched ordered decoded page identity')));
    assert.ok(!initial.errors.some(error=>error.includes('mismatched authenticated account refresh')));
    assert.ok(initial.maxByRoute['account-refresh-changes']);
    for (const details of [real, replay]) {
        details.requestReports.push({ flow: 'cold-snapshot', label: 'extra-cold-command', started: 0, errors: [], requests: [] });
        assert.ok(exact().errors.includes('cold-snapshot: mismatched ordered decoded page identity'));
        details.requestReports.pop();
    }
    assert.ok(!initial.errors.includes('Missing same-process replay fence or worker poll evidence'));
    replay.ledgerReplay.polls[1].afterCount = 0;
    assert.ok(exact().errors.includes('Missing same-process replay fence or worker poll evidence'));
    replay.ledgerReplay.polls[1].afterCount = 1;
    replay.ledgerReplay.polls[1].workerPid = 13;
    assert.ok(exact().errors.includes('Missing same-process replay fence or worker poll evidence'));
    replay.ledgerReplay.polls[1].workerPid = 12;
    replay.requestReports[1].requests[0].responseSha256 = 'd'.repeat(64);
    const corrupted = exact();
    assert.ok(corrupted.errors.includes('refreshed-snapshot: mismatched authenticated account refresh'));
    assert.ok(corrupted.errors.some(error=>error.includes('peakServiceBytes 678723584 exceeds 536870912')));
    replay.requestReports[1].requests[0].responseSha256 = 'b'.repeat(64);
    replay.ledgerReplay.fences[3].ktorPid = 14;
    assert.ok(exact().errors.includes('Missing same-process replay fence or worker poll evidence'));
    replay.ledgerReplay.identity.v3.epochHash = 'c'.repeat(64);
    assert.ok(exact().errors.includes('Checkpoint scope, versions or epochs do not match'));
    delete replay.ledgerReplay;
    assert.ok(exact().errors.includes('Checkpoint scope, versions or epochs do not match'));
});


test('one verified account changes request uses every original version-query limit', () => {
    const { http } = JSON.parse(readFileSync(new URL('./budgets.json', import.meta.url)));
    assert.deepEqual(http.routes.changes, http.routes.version);
    const flow = 'refreshed-snapshot';
    const route = 'account-refresh-changes';
    const limits = requestLimits(http, { [flow]: { changes: {} } }, () => route);
    const coverage = { [flow]: { [route]: { minimum: 1, maximum: 1, statuses: [200] } } };
    const real = {
        flow, route, sequence: 1, status: 200, concurrent: false, serverMs: 500, clientMs: 502,
        requestWireBytes: 0, requestDecodedBytes: 0, responseWireBytes: 262144, responseDecodedBytes: 262144,
    };
    const replay = {
        ...real, isolated: true, prewarmed: true, asserted: true, method: 'linux-cgroup-v2-memory-peak',
        baselineServiceBytes: 536870912 - 16777216, peakServiceBytes: 536870912,
    };
    const evaluate = (original, window) => evaluateImportRequests(limits, coverage,
        { requests: [original], replays: [window] }, http.maxConcurrentServiceBytes);
    assert.equal(evaluate(real, replay).ok, true);
    for (const [field, value] of Object.entries({
        serverMs: 500.001, requestWireBytes: 1, requestDecodedBytes: 1,
        responseWireBytes: 262145, responseDecodedBytes: 262145,
    })) {
        const result = evaluate({ ...real, [field]: value }, { ...replay, [field]: value });
        assert.ok(result.errors.some(error => error.includes(`${field} ${value} exceeds`)));
    }
    assert.ok(evaluate(real, { ...replay, peakServiceBytes: 536870913, baselineServiceBytes: 536870913 - 16777216 })
        .errors.some(error => error.includes('peakServiceBytes 536870913 exceeds')));
    assert.ok(evaluate(real, { ...replay, baselineServiceBytes: replay.baselineServiceBytes - 1 })
        .errors.some(error => error.includes('serviceIncreaseBytes 16777217 exceeds')));
    assert.ok(evaluate({ ...real, flow: 'prepare' }, { ...replay, flow: 'prepare' })
        .errors.some(error => error.includes('unexpected request')));
});

test('a changes route without the authenticated shape does not receive the account refresh budget', () => {
    const { http } = JSON.parse(readFileSync(new URL('./budgets.json', import.meta.url)));
    const make = patch => ({
        fixture: {}, checks: { completed: true, controls: { cancelled: true, recovered: true } },
        requestReports: [{ flow: 'refreshed-snapshot', started: 1, label: 'refresh', errors: [],
            requests: [{ sequence: 1, flow: 'refreshed-snapshot', route: 'changes', status: 200,
                responseWireBytes: 300000, responseDecodedBytes: 300000, accountPatch: patch }] }],
    });
    const result = evaluateMaximumHttpGate(make(null), make(null), http, true);
    assert.ok(result.errors.some(error => error.includes('lack an authenticated single-account refresh witness')));
    assert.equal(result.maxByRoute['account-refresh-changes'], undefined);
    assert.equal(result.ok, false);
});
