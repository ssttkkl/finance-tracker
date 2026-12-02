import assert from 'node:assert/strict';
import test from 'node:test';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { dailyScenarios, scoreDailyCli } from './daily-cli-gate.mjs';

test('requires every public leaf and registered scenario, with its authorized budget', () => {
    const scenarios = dailyScenarios({ requireBudgets: true });
    assert.equal(new Set(scenarios.map(scenario => scenario.command).filter(command => !command.startsWith('--'))).size, 58);
    assert.ok(scenarios.some(scenario => scenario.id === 'import.prepare.multi'));
    assert.equal(scenarios.length, 76);
    assert.throws(() => scoreDailyCli([], []), /missing executors/);
});

test('inherits scenario budgets from their exact historical IDs', () => {
    const scenarios = new Map(dailyScenarios().map(scenario => [scenario.id, scenario]));
    const budget = id => {
        const { budgetSource, budgetMs, maxRssBytes, warmups, samples } = scenarios.get(id);
        return [budgetSource, budgetMs, maxRssBytes / 2 ** 20, warmups, samples];
    };
    assert.deepEqual(budget('cash.list'), ['cli.cash-list', 1000, 192, 5, 30]);
    assert.deepEqual(budget('cash.list.online'), ['large.cash-online', 1000, 128, 5, 30]);
    assert.deepEqual(budget('cash.list.refresh'), ['large.cash-refresh', 3000, 256, 5, 30]);
    assert.deepEqual(budget('import.prepare.multi'), ['import.prepare', 5000, 256, 5, 30]);
    assert.deepEqual(budget('import.review.multi'), ['import.review', 3000, 256, 5, 30]);
    assert.deepEqual(budget('import.confirm.single'), ['import.confirm', 3000, 256, 5, 30]);
    assert.deepEqual(budget('import.resume'), ['import.resume', 3000, 256, 5, 30]);
    assert.deepEqual(budget('version'), ['cli.help', 300, 96, 5, 30]);
    assert.deepEqual(budget('import.cancel-confirmation'), ['large.cancel-confirmation', 3000, 128, 5, 30]);
    assert.deepEqual(budget('import.account.currencies.noop'), ['import.extend-account', 2000, 256, 5, 30]);
    assert.equal(scoreDailyCli([...scenarios.keys()], []).ok, false);
    assert.throws(() => scoreDailyCli(['unexpected'], []), /unknown daily executor/);
    assert.throws(() => scoreDailyCli(['help', 'help'], []), /duplicate daily executor/);
});

test('the three newly approved scenarios enforce both exact thresholds', () => {
    const scenarios = dailyScenarios({ requireBudgets: true });
    const ids = scenarios.map(scenario => scenario.id);
    const events = scenarios.flatMap(({ id, budgetMs, maxRssBytes }) => [
        ...Array.from({ length: 5 }, () => ({ id, asserted: true, warmup: true })),
        ...Array.from({ length: 30 }, () => ({ id, asserted: true, ms: budgetMs, rssBytes: maxRssBytes })),
    ]);
    assert.ok(scoreDailyCli(ids, events).ok);
    for (const id of ['version', 'import.cancel-confirmation', 'import.account.currencies.noop']) {
        const excessTime = events.map(event => event.id === id && !event.warmup ? { ...event, ms: event.ms + 1 } : event);
        assert.ok(scoreDailyCli(ids, excessTime).errors.some(message => message.startsWith(id + ':') && message.includes('ms exceeds')));
        const first = events.findIndex(event => event.id === id && !event.warmup);
        const excessMemory = events.map((event, index) => index === first ? { ...event, rssBytes: event.rssBytes + 1 } : event);
        assert.ok(scoreDailyCli(ids, excessMemory).errors.some(message => message.startsWith(id + ':') && message.includes('B exceeds')));
    }
});

test('daily matrix covers every scenario once and bounds reset-heavy shards', () => {
    const runner = fileURLToPath(new URL('./run-daily-cli.mjs', import.meta.url));
    const execute = (...args) => spawnSync(process.execPath, [runner, ...args], { encoding: 'utf8' });
    const planned = execute('--plan');
    assert.equal(planned.status, 0, planned.stderr);
    const { include } = JSON.parse(planned.stdout);
    assert.equal(new Set(include.map(part => part.lane)).size, 9);
    const ids = include.flatMap(part => {
        const cases = JSON.parse(part.cases);
        if (['cash-writes', 'categories', 'import-confirmation', 'import-accounts'].includes(part.lane))
            assert.ok(cases.length <= 2);
        return cases;
    });
    assert.deepEqual(ids.sort(), dailyScenarios().map(scenario => scenario.id).sort());

    for (const [lane, cases, message] of [
        ['categories', 'null', /nonempty list/],
        ['categories', '["category.create","category.create"]', /duplicate/],
        ['categories', '["help"]', /outside its logical lane/],
        ['categories', '["does-not-exist"]', /unknown installed CLI scenario/],
    ]) {
        const invalid = execute('--shard', lane, cases);
        assert.notEqual(invalid.status, 0);
        assert.match(invalid.stderr, message);
    }
});

test('installed evidence scoring retains untouched shards and rejects stale evidence for a rerun shard', async () => {
    const { summarizeDailyCli } = await import('./summarize-daily-cli.mjs');
    const { mkdirSync, mkdtempSync, rmSync, writeFileSync } = await import('node:fs');
    const { tmpdir } = await import('node:os');
    const { join } = await import('node:path');
    const root = mkdtempSync(join(tmpdir(), 'ft-daily-summary-'));
    try {
        const plan = { include: [
            { lane: 'tools-session', part: 1, cases: '["help","version"]' },
            { lane: 'directories', part: 1, cases: '["category.list"]' },
        ] };
        const events = id => [
            ...Array.from({ length: 5 }, () => ({ id, asserted: true, warmup: true })),
            ...Array.from({ length: 30 }, (_, index) => ({ id, asserted: true, ms: index + 1, rssBytes: 32 })),
        ];
        const save = (name, data, exit) => {
            const dir = join(root, name);
            mkdirSync(dir);
            writeFileSync(join(dir, 'events.jsonl.raw'), data.map(record => JSON.stringify(record)).join('\n') + '\n');
            writeFileSync(join(dir, 'measure-exit-code.txt'), String(exit));
        };
        save('daily-cli-tools-session-1-1', [...events('cli.help'), ...events('version').slice(0, 19)], 124);
        save('daily-cli-directories-1-1', events('category.list'), 0);
        const [help, version, category] = summarizeDailyCli(plan, root, [{ name: 'Installed CLI (directories / 1)' }], 2);
        assert.deepEqual([help.state, help.ms, help.samples], ['measured', 29, 30]);
        assert.deepEqual([version.state, version.warmups, version.samples], ['timeout', 5, 14]);
        assert.deepEqual([category.state, category.samples], ['archive', 0]);
        const retry = summarizeDailyCli(plan, root, [], 2);
        assert.equal(retry[2].state, 'measured');
    } finally {
        rmSync(root, { recursive: true, force: true });
    }
});
