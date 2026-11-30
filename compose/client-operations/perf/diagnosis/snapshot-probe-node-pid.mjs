import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { realpathSync } from 'node:fs';
import { basename } from 'node:path';

export function nodeChildOf(wrapper) {
    assert.ok(Number.isSafeInteger(wrapper) && wrapper > 1);
    const children = execFileSync('ps',['-ax','-o','pid=,ppid=,comm='],{encoding:'utf8'})
        .split('\n').flatMap(line=>{
            const match=line.match(/^\s*(\d+)\s+(\d+)\s+(.+?)\s*$/);
            return match && Number(match[2])===wrapper && basename(match[3])==='node' ? [Number(match[1])] : [];
        });
    assert.equal(children.length,1,'Expected the timed process to own exactly one Node child');
    const [target] = children;
    if (process.platform==='linux')
        assert.equal(realpathSync('/proc/'+target+'/exe'),realpathSync(process.execPath));
    assert.equal(Number(execFileSync('ps',['-p',String(target),'-o','ppid='],{encoding:'utf8'}).trim()),wrapper);
    return target;
}
