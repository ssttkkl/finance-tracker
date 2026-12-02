import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { evaluate } from './gate.mjs';

const load = name => JSON.parse(readFileSync(new URL(name, import.meta.url)));
const definitions = load('./daily-cli-scenarios.json');
const maximumSources = new Map([
    ['cash.list.first', 'large.cash-first'], ['cash.list.refresh', 'large.cash-refresh'],
    ['cash.list.online', 'large.cash-online'], ['cash.list.offline', 'large.cash-offline'],
    ['import.confirm.no-wait', 'large.confirm-no-wait'], ['import.status', 'large.confirmation-status'],
    ['import.cancel-confirmation', 'large.cancel-confirmation'],
]);
const previous = new Map(load('./budgets.json').scenarios.map(scenario => [scenario.id, scenario]));

const eventAliases = new Map([
    ['help', 'cli.help'],
    ['cash.list', 'cli.cash-list'],
    ['cash.summary', 'cli.cash-summary'],
    ['import.items', 'cli.import-items'],
    ['import.item', 'cli.import-item'],
    ['import.processing', 'cli.import-processing'],
]);

export const dailyEventId = id => eventAliases.get(id) ?? id;

export function dailyScenarios({ requireBudgets = false } = {}) {
    const ids = new Set();
    return definitions.map(([id, command, budgetSource]) => {
        assert.ok(!ids.has(id), `duplicate daily scenario: ${id}`);
        ids.add(id);
        const budget = previous.get(budgetSource);
        assert.ok(budget?.job !== 'maximum' || maximumSources.get(id) === budgetSource,
            `historical maximum budget is not equivalent: ${id}`);
        assert.ok(!budgetSource || budget, `unknown budget source: ${budgetSource}`);
        if (requireBudgets) {
            assert.ok(Number.isSafeInteger(budget?.budgetMs) && budget.budgetMs > 0 &&
                Number.isSafeInteger(budget.maxRssBytes) && budget.maxRssBytes > 0, `missing budget: ${id}`);
        }
        return { id, command, budgetSource, budgetMs: budget?.budgetMs, maxRssBytes: budget?.maxRssBytes,
            warmups: 5, samples: 30 };
    });
}

export function scoreDailyCli(executorIds, events, commandOk = true) {
    const scenarios = dailyScenarios();
    const expected = new Set(scenarios.map(scenario => scenario.id));
    const provided = new Set(executorIds);
    assert.equal(provided.size, executorIds.length, 'duplicate daily executor');
    for (const id of provided) assert.ok(expected.has(id), `unknown daily executor: ${id}`);
    const missing = [...expected].filter(id => !provided.has(id));
    assert.equal(missing.length, 0, `missing executors: ${missing.join(', ')}`);
    return evaluate(dailyScenarios({ requireBudgets: true }), events, commandOk);
}
