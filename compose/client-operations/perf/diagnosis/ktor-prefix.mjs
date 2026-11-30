import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {appendFileSync, readFileSync} from 'node:fs';
import {join} from 'node:path';
import {setTimeout as pause} from 'node:timers/promises';

export function prefixProbe(java, evidenceDir, parent, service, worker) {
    const path = join(parent,'ktor-'+process.pid);
    const timeline = join(evidenceDir,'ktor-prefix.jsonl');
    const runtime = join(evidenceDir,'ktor-prefix-jvm.jsonl');
    function sampleFile(file, keys, separator, scale = 1) {
        const rows = readFileSync(file,'utf8').split('\n');
        return Object.fromEntries(keys.map(key => {
            const row = rows.find(line => line.startsWith(key + separator));
            return [key, row ? Number.parseInt(row.slice(key.length + 1),10) * scale : null];
        }));
    }
    function processSample(pid) {
        if (!pid) return null;
        return {pid,...sampleFile('/proc/'+pid+'/status',['VmRSS','RssAnon','RssFile','Threads'],':'),
            group:readFileSync('/proc/'+pid+'/cgroup','utf8').trim().split('::').at(-1)};
    }
    const mark = (event, details = {}) => {
        const variants = [processSample(service.pid),processSample(worker?.pid)];
        for (const variant of variants) if (variant) {
            for (const key of ['VmRSS','RssAnon','RssFile']) if (variant[key] !== null) variant[key] *= 1024;
        }
        appendFileSync(timeline,JSON.stringify({event, epochMs:Date.now(), ...details,
            current:Number(readFileSync(join(path,'memory.current'),'utf8')),
            members:readFileSync(join(path,'cgroup.procs'),'utf8').trim().split(/\s+/).map(Number),
            ...sampleFile(join(path,'memory.stat'),['anon','file','kernel','sock','slab'],' '),
            service:variants[0],worker:variants[1]})+'\n');
    };
    function attach() {
        const jar=process.env.FT_PERF_KTOR_RESIDENCY_JAR;
        if (!jar) return;
        mark('before_attach');
        execFileSync(java,['-cp',jar,'KtorResidency',String(service.pid),jar,runtime],{stdio:'pipe',timeout:20_000});
        mark('after_attach');
    }
    let label;
    let requestIndex=0;
    let receiptActive = false;
    let receiptSampleTimer;
    const sampleReceipt = () => mark('receipt_window_sample');
    function startReceiptSamples() {
        if (receiptSampleTimer !== undefined) return;
        receiptSampleTimer = setInterval(sampleReceipt, 8);
        receiptSampleTimer.unref();
    }
    function stopReceiptSamples() {
        clearInterval(receiptSampleTimer);
        receiptSampleTimer = undefined;
    }
    return {
        mark,
        attach,
        begin(currentLabel) { label = currentLabel; mark('command_start',{label}); },
        end() { stopReceiptSamples(); mark('command_end',{label}); label=undefined; },
        request(route, path, method, page) {
            const no = ++requestIndex;
            const id = label;
            const coordinates=page?{section:page.section,offset:page.offset,fragmentOffset:page.fragmentOffset}:undefined;
            const category=route !== 'unclassified' ? route : (path.startsWith('/api/v1/auth/')?'auth':
                path.startsWith('/api/v1/workspaces')?'workspace':'other');
            if (route === 'receiptPage' && id?.endsWith('-import-resume')) {
                receiptActive = true;
                startReceiptSamples();
            } else if (receiptActive) {
                receiptActive = false;
                stopReceiptSamples();
            }
            mark('request_start',{no,label:id,route:category,method,coordinates});
            return status=>mark('request_end',{no,label:id,route:category,method,coordinates,status});
        },
        async finish() {
            mark('sequence_complete');
            if (process.env.FT_PERF_KTOR_RESIDENCY_JAR) await pause(1200);
            mark('settled');
            const currentGroup=processSample(service.pid).group;
            assert.notEqual(currentGroup,processSample(worker.pid).group);
        },
    };
}
