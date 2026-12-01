import { execFileSync } from 'node:child_process';
import { lstatSync, readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { dailyEventId, dailyScenarios } from './daily-cli-gate.mjs';
import { evaluate } from './gate.mjs';

function readArtifact(path, cap) {
    try {
        const info = lstatSync(path);
        return info.isFile() && info.size <= cap ? readFileSync(path, 'utf8') : null;
    } catch (failure) {
        if (failure.code === 'ENOENT' || failure.code === 'ENOTDIR') return null;
        throw failure;
    }
}

export function summarizeDailyCli(plan, root, jobs, attempt) {
    const scenarios = new Map(dailyScenarios({ requireBudgets: true }).map(scenario => [scenario.id, scenario]));
    const artifacts = new Set(readdirSync(root, { withFileTypes: true }).filter(entry => entry.isDirectory()).map(entry => entry.name));
    const currentJobs = new Set(jobs.map(job => job.name));
    return plan.include.flatMap(({ lane, part, cases }) => {
        const current = currentJobs.has(`Installed CLI (${lane} / ${part})`);
        const name = Array.from({ length: current ? 1 : attempt }, (_, index) => `daily-cli-${lane}-${part}-${attempt - index}`)
            .find(candidate => artifacts.has(candidate));
        const folder = name && join(root, name);
        const plannedIds = JSON.parse(cases);
        const expectedIds = new Map(plannedIds.map(id => [dailyEventId(id), id]));
        const raw = folder && readArtifact(join(folder, 'events.jsonl.raw'), 512 * 1024);
        const exit = folder && readArtifact(join(folder, 'measure-exit-code.txt'), 8)?.trim();
        const timedOut = exit === '124' || exit === '137';
        const events = new Map(plannedIds.map(id => [id, []]));
        let malformed = false;
        if (raw) {
            for (const line of raw.slice(0, raw.lastIndexOf('\n') + 1).split('\n')) {
                if (!line) continue;
                try {
                    const event = JSON.parse(line);
                    const id = expectedIds.get(event.id);
                    if (!id) { malformed = true; break; }
                    events.get(id).push({ ...event, id });
                } catch {
                    malformed = true;
                    break;
                }
            }
        }
        return plannedIds.map(id => {
            const scenario = scenarios.get(id);
            const result = evaluate([scenario], events.get(id));
            const { warmups, sampleCount: samples, ms, rssBytes } = result.results[0];
            const valid = !malformed && result.valid;
            const state = valid ? 'measured' : malformed ? 'invalid' : timedOut ? 'timeout'
                : raw ? 'execution' : folder ? 'setup' : 'archive';
            return { id, budgetMs: scenario.budgetMs, maxRssBytes: scenario.maxRssBytes, state, warmups, samples,
                ...(valid ? { ms, rssBytes } : {}) };
        });
    });
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
    const [root, jobsFile, attemptString] = process.argv.slice(2);
    const attempt = Number(attemptString);
    if (!Number.isSafeInteger(attempt) || attempt < 1 || attempt > 100) throw new Error('invalid workflow attempt');
    const plan = JSON.parse(execFileSync(process.execPath,
        [fileURLToPath(new URL('./run-daily-cli.mjs', import.meta.url)), '--plan'], { encoding: 'utf8' }));
    const jobs = JSON.parse(readFileSync(jobsFile, 'utf8'));
    console.log(JSON.stringify({ rows: summarizeDailyCli(plan, root, jobs, attempt) }));
}
