import { appendFileSync, readFileSync } from 'node:fs';
import { getHeapCodeStatistics, getHeapSpaceStatistics, getHeapStatistics } from 'node:v8';
import { PerformanceObserver } from 'node:perf_hooks';

const artifacts=process.env.FT_ACCOUNT_FRONTIER;
const enabled=artifacts && process.env.FT_PERF_SHARED_GROUP === 'account' && process.env.FT_PERF_SHARED_SECTION === 'snapshot';
const tick=()=>Number(process.hrtime.bigint()/1000n);
const keys= new Set(['Rss','Pss','Anonymous','Private_Dirty','Private_Clean','Shared_Dirty','Shared_Clean','Swap','AnonHugePages']);
function readTotals(text) {
    const totals = {};
    for (const line of text.split('\n')) {
        const fields=/^(\w+):\s+(\d+) kB$/.exec(line);
        if (fields && keys.has(fields[1])) totals[fields[1]]=Number(fields[2])*1024;
    }
    return totals;
}
function mappingKinds(text) {
    const kinds={};
    let kind='unknown';
    for (const line of text.split('\n')) {
        const header=/^[0-9a-f]+-[0-9a-f]+\s+([-rwxps]+)\s+[0-9a-f]+\s+[0-9a-f]+:[0-9a-f]+\s+\d+\s*(.*)$/.exec(line);
        if (header) {
            const [,perms,name]=header;
            kind = name.includes('sqlite') || name.includes('.db-shm') || name.includes('.db-wal') ? 'sqlite' :
                name.endsWith('/node') ? 'nodeExecutable' :
                name.startsWith('/') ? perms.includes('x') ? 'otherExecutable' : 'otherFiles' :
                !name || name.startsWith('[anon') ? perms.includes('x') ? 'anonymousExecutable' : 'anonymous' :
                name === '[heap]' ? 'nativeHeapMapping' : 'otherSpecial';
        } else if (line.startsWith('Rss:') || line.startsWith('Anonymous:') || line.startsWith('Pss:')) {
            const fields=/^(\w+):\s+(\d+) kB$/.exec(line);
            const target=kinds[kind]??={};
            target[fields[1]]=(target[fields[1]]??0)+Number(fields[2])*1024;
        }
    }
    return kinds;
}
export function sampleProcess(pid) {
    let iteration=0;
    function sample() {
        const start=tick();
        try {
            const totals=readTotals(readFileSync('/proc/'+pid+'/smaps_rollup','utf8'));
            const kinds=iteration++%4===0 ? mappingKinds(readFileSync('/proc/'+pid+'/smaps','utf8')) : null;
            appendFileSync(artifacts+'/maps.jsonl',JSON.stringify({pid,start,end:tick(),totals,kinds})+'\n');
        } catch (e) {
            if (e.code!=='ENOENT' && e.code!=='ESRCH') throw e;
        }
    }
    sample();
    const timer=setInterval(sample,50);
    return ()=>clearInterval(timer);
}
globalThis.ftAccountFrontier={ start(){}, mark(){} };
if (enabled) {
    let scenario=null, iteration=null;
    function record(phase,extra={}) {
        const at=tick();
        const memory=process.memoryUsage();
        const status=readFileSync('/proc/self/status','utf8');
        const vmHwm=Number(/^VmHWM:\s+(\d+) kB$/m.exec(status)[1])*1024;
        const spaces=getHeapSpaceStatistics();
        const physical=getHeapStatistics().total_physical_size;
        const code=getHeapCodeStatistics();
        appendFileSync(artifacts+'/spaces.jsonl',JSON.stringify({
            pid:process.pid,at,phase,scenario,iteration,...memory,vmHwm,spaces,physical,code,...extra,
        })+'\n');
    }
    globalThis.ftAccountFrontier={
        start(id,index) { scenario=id; iteration=index; },
        mark(phase) {
            if (phase.startsWith('window_') && ![0,4,5,34].includes(iteration)) return;
            record(phase);
        },
    };
    record('entry_module_evaluation');
    new PerformanceObserver((list)=>{
        for(const gc of list.getEntries()) record('natural_gc',{kind:gc.detail.kind,gcStartMs:gc.startTime,gcDurationMs:gc.duration});
    }).observe({entryTypes:['gc']});
}
