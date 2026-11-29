import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { appendFileSync, readFileSync } from 'node:fs';
import { PerformanceObserver } from 'node:perf_hooks';

function method(instance, name, arity) {
    for (let proto=instance;proto;proto=Object.getPrototypeOf(proto)) {
        const match=Object.getOwnPropertyNames(proto).find(key=>key===name || key.startsWith(name+'_') &&
            typeof proto[key]==='function' && proto[key].length===arity);
        if (match && typeof instance[match]==='function' && instance[match].length===arity) return instance[match].bind(instance);
    }
    throw new Error('Compiled method unavailable: '+name);
}

function property(value, name) {
    const matches=Object.keys(value).filter(key=>key===name || key.startsWith(name+'_'));
    assert.equal(matches.length,1,'Compiled value unavailable: '+name);
    return value[matches[0]];
}

function insideTest() {
    return process.env.FT_PERF_SHARED_WORKER==='1' && process.env.FT_PERF_SHARED_GROUP==='category' &&
        process.env.FT_PERF_SHARED_SECTION==='snapshot' && ['timeline','graph'].includes(process.env.FT_CATEGORY_DIAGNOSTIC_MODE);
}

if (insideTest()) {
    const target=process.env.FT_CATEGORY_DIAGNOSTIC_TRACE;
    const expected=Number(process.env.FT_CATEGORY_DIAGNOSTIC_ROWS);
    assert.equal(expected,10000);
    assert.ok(target);
    const emit = (kind, facts) => appendFileSync(target,JSON.stringify({kind,...facts})+'\n');
    const phase = (label,count) => {
        const {rss,heapUsed,heapTotal,external,arrayBuffers}=process.memoryUsage();
        const hwm = process.platform==='linux'
            ? 1024*Number(/^VmHWM:\s+(\d+) kB$/m.exec(readFileSync('/proc/self/status','utf8'))?.[1])
            : null;
        emit('phase',{label,time:performance.now(),rss,hwm,heapUsed,heapTotal,external,arrayBuffers,count});
    };
    const observer=new PerformanceObserver(list=>{
        for (const entry of list.getEntries()) emit('gc',{start:entry.startTime,duration:entry.duration,flags:entry.detail.flags,kindCode:entry.detail.kind});
    });
    observer.observe({entryTypes:['gc']});

    let saveDigest;
    let snapshotDigest;
    let buildEncoding;
    let snapshot;
    let iteration=0;
    let probeDone=false;
    const listNames=['cashTransactions','cashTransactionComponents','cashEntries','cashEntryMembers'];
    const getList = key => property(property(snapshot,'facts'),key);
    const count = list => {
        for (const name of Object.keys(list)) if (Array.isArray(list[name])) return list[name].length;
        throw new Error('List does not have a recognizable compiled array backing');
    };

    globalThis.ftCategoryRetention={
        phase,
        encoder(factory) {
            if (!buildEncoding) phase('verified_snapshot_before_save');
            buildEncoding ??= factory;
        },
        assembly(value) {
            const prototype=Object.getPrototypeOf(value);
            const append=Object.getOwnPropertyNames(prototype).find(name=>name.startsWith('append_') &&
                typeof prototype[name]==='function' && prototype[name].length===1);
            const staged=Object.getOwnPropertyNames(prototype).find(name=>name.startsWith('decodeDirect_') &&
                typeof prototype[name]==='function' && prototype[name].length===2);
            if (staged) {
                const decode=prototype[staged];
                value[staged]=function(...args) {
                    phase('decode_staged_start');
                    const callback=decode.apply(this,args);
                    phase('decode_staged_finish');
                    return ()=>{
                        phase('staged_append_start');
                        callback();
                        phase('staged_append_finish');
                    };
                };
            }
            if (!append) {
                phase('append_probe_unavailable');
                return;
            }
            const original=prototype[append];
            value[append]=function(page) {
                phase('typed_append_start');
                const result=original.call(this,page);
                phase('typed_append_finish');
                return result;
            };
        },
        store(store) {
            if (store.error) return store;
            const write=store.writeLedgerSnapshot;
            const close=store.close;
            if (typeof write==='function') store.writeLedgerSnapshot=function(slot,meta,cursor) {
                const hash=createHash('sha256');
                let bytes=0;
                const snapshotHash=createHash('sha256');
                let snapshotState='header';
                phase('save_start');
                const result=write.call(this,slot,meta,()=>{
                    const read=cursor();
                    return ()=>{
                        const part=read();
                        if (part!==null) {
                            hash.update(part);
                            bytes+=Buffer.byteLength(part);
                            if (snapshotState==='body' && part==='}},"synced_at":') {
                                snapshotHash.update('}}');
                                snapshotState='complete';
                            }
                            if (snapshotState==='body') snapshotHash.update(part);
                            if (snapshotState==='header' && part.includes('"snapshot":')) {
                                snapshotHash.update(part.split('"snapshot":')[1]);
                                snapshotState='body';
                            }
                        }
                        return part;
                    };
                });
                saveDigest=hash.digest('hex');
                assert.equal(snapshotState,'complete');
                snapshotDigest=snapshotHash.digest('hex');
                emit('snapshot_hash',{digest:snapshotDigest});
                phase('save_finish',bytes);
                return result;
            };
            if (typeof close==='function') store.close=function(commit) {
                const result=close.call(this,commit);
                if (saveDigest && !snapshot) phase('host_closed');
                return result;
            };
            return store;
        },
        directory(current) {
            if (!snapshot) {
                phase('directory_before_warmup');
                snapshot=current;
            } else assert.strictEqual(current,snapshot,'Category operation replaced the detached snapshot');
        },
        sample() {
            iteration++;
            if (iteration===5) phase('after_five_warmups');
            if (iteration!==35) return;
            phase('after_thirty_samples');
            const counts=Object.fromEntries(listNames.map(name=>[name,count(getList(name))]));
            assert.ok(Object.values(counts).every(value=>value===expected),'Incomplete production snapshot');
            assert.equal(count(getList('accounts')),50);
            assert.equal(count(getList('cashCategories')),1000);
            assert.equal(count(getList('cashSourceBindings')),0);
            assert.equal(count(getList('transactionRelations')),0);
            emit('counts',counts);
            phase('random_reads_start');
            const getBySection=listNames.map(name=>method(getList(name),'get',1));
            for (let i=0;i<127;i++) {
                const row=(i*167)%expected;
                for (const get of getBySection) assert.strictEqual(get(row),get(row));
                assert.ok(['12.34','-10.25'].includes(property(getBySection[0](row),'amount')));
                assert.equal(property(getBySection[0](row),'recordOrigin'),'manual');
                assert.ok(property(getBySection[3](row),'standaloneValues'));

            }
            phase('random_reads_finish',127*getBySection.length);
            assert.ok(saveDigest && buildEncoding,'No production format-1 save after full decode');
            phase('detached_serialize_start');
            const iterator=method(buildEncoding(),'iterator',0)();
            const has=method(iterator,'hasNext',0);
            const next=method(iterator,'next',0);
            const encoding=createHash('sha256');
            let bytes=0;
            while (has()) {
                const part=next();
                encoding.update(part);
                bytes+=Buffer.byteLength(part);
            }
            assert.equal(encoding.digest('hex'),saveDigest,'Detached full snapshot changed its encoded values');
            phase('detached_serialize_finish',bytes);
            probeDone=true;
        },
    };
    process.once('beforeExit',()=>{
        if (!probeDone) process.exitCode=1;
        for (const entry of observer.takeRecords()) emit('gc',{start:entry.startTime,duration:entry.duration,
            flags:entry.detail.flags,kindCode:entry.detail.kind});
        observer.disconnect();
    });
}
