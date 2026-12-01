import { createHash } from 'node:crypto';
import { pathToFileURL } from 'node:url';
import { join } from 'node:path';
const [oldRoot,newRoot] = process.argv.slice(2);
const modules = [];
for(const root of [oldRoot,newRoot]) {
    modules.push(await import(pathToFileURL(join(root,'FinanceTracker-business-domain.mjs'))));
}
const {ordinaryImportSources} = await import(pathToFileURL(join(oldRoot,'cli-fixture.mjs')));
const fn=(module,prefix)=>Object.entries(module).find(([key])=>key.startsWith(prefix))[1];
function fullCapture(module,name,input) {
    const bytes=new Int8Array(Buffer.from(input));
    const doc=fn(module,'readLocalCashCsvDocument')(bytes,null);
    const capture=fn(module,'streamPrepareCashStatement')('fixed-ref',name,'text/csv',null,null,bytes,doc);
    const parts=capture.pieces_1.iterator_jk1svi_k$();
    let text='';
    while(parts.hasNext_bitz1p_k$()) text+=parts.next_20eer_k$();
    if(JSON.parse(text).version!==1) throw Error('expected V1 capture');
    return Buffer.from(text);
}
const proof = ordinaryImportSources().map(([name,input])=>{
    const [before,after]=modules.map(module=>fullCapture(module,name,input));
    if(!before.equals(after)) throw Error(name+' capture differs');
    return {name, bytes:before.length, sha256:createHash('sha256').update(before).digest('hex')};
});
const timestamps = [
    '0001-01-01T00:00:00', '0000-01-01T00:00:00', '9999-12-31T23:59:59',
    '2024-02-29T23:59:59', '1900-02-29T23:59:59', '2024-02-29T24:00:00',
    '1991-04-14T02:30:00', '1991-09-15T01:30:00', '2024-13-01T00:00:00',
    '  2024-02-29 23:59:59  ', '20240229T235959', '20240229', '2024-02-29T23:59:59Z',
    '2024-02-29T23:59:59+05:30', '2024-02-29T23:59:59-01:30',
    '2024-02-29T23:59:59.123456789', '20240229T235959,123456789+0800',
    '2024-02-29X23:59:59', '２０２４-02-29T23:59:59', '2024-02-29T23:59:60',
    '2024-02-29T23:59:59+99:00', '', 'bad'
];
function outcome(parse,input,source) {
    try { return [true,parse(input,source)]; }
    catch (e) { return [false,e.name,e.message]; }
}
let vectors = 0;
for (const source of ['alipay','wechat','ccb_debit','icbc_credit','icbc_debit','unknown']) {
    for (const timestamp of timestamps) {
        const [a,b]=modules.map(m=>outcome(m.diagnosticStatementTimestamp,timestamp,source));
        if(JSON.stringify(a)!==JSON.stringify(b)) throw Error(source+' '+timestamp+' differs');
        vectors++;
    }
}
console.log(JSON.stringify({proof,vectors},null,2));
