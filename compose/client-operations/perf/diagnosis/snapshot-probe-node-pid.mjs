import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync, realpathSync } from 'node:fs';
import { basename, join } from 'node:path';

function procNodeChild(wrapper) {
    const status = pid => readFileSync(join('/proc', String(pid), 'status'), 'utf8');
    const exe = pid => realpathSync(join('/proc', String(pid), 'exe'));
    const launchedNode = realpathSync(process.execPath);
    assert.equal(basename(exe(wrapper)), 'time');
    let parent = wrapper;
    for (let depth=0; depth<2; depth++) {
        const children = readFileSync(join('/proc', String(parent), 'task', String(parent), 'children'),'utf8').trim();
        assert.match(children,/^[1-9]\d*$/,'Expected one owned child of the timed process');
        const child = Number(children);
        assert.equal(Number(/^PPid:[ \t]+(\d+)[ \t]*$/m.exec(status(child))?.[1]),parent);
        const actual = exe(child);
        if (actual===launchedNode) return child;
        assert.ok(['sh','dash','bash','env'].includes(basename(actual)),'Unexpected executable below the timer');
        parent=child;
    }
    throw new Error('No verified Node executable below the timer');
}

export function nodeChildOf(wrapper) {
    assert.ok(Number.isSafeInteger(wrapper) && wrapper > 1);
    if (process.platform==='linux') return procNodeChild(wrapper);
    const children = execFileSync('ps',['-ax','-o','pid=,ppid=,comm='],{encoding:'utf8'})
        .split('\n').flatMap(line=>{
            const match=line.match(/^\s*(\d+)\s+(\d+)\s+(.+?)\s*$/);
            return match && Number(match[2])===wrapper && ['node','node-MainThread'].includes(basename(match[3])) ? [Number(match[1])] : [];
        });
    assert.equal(children.length,1,'Expected the timed process to own exactly one Node child');
    const [target] = children;
    assert.equal(Number(execFileSync('ps',['-p',String(target),'-o','ppid='],{encoding:'utf8'}).trim()),wrapper);
    return target;
}
