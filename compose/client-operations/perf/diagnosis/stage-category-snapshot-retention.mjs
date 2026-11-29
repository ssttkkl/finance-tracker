import assert from 'node:assert/strict';
import { copyFileSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join, resolve } from 'node:path';

const build = resolve(process.argv[2]);
const sources = readdirSync(build,{recursive:true}).filter(name=>name.endsWith('.mjs')).map(name=>({
    name, content:readFileSync(join(build,name),'utf8'),
}));

function patch(name, transform) {
    const source = sources.find(file=>file.name===name);
    assert.ok(source,name+' was not staged');
    source.content=transform(source.content);
}

function once(pattern, insert, label) {
    const matches=sources.flatMap(source=>[...source.content.matchAll(pattern)].map(match=>({source,match})));
    assert.equal(matches.length,1,label);
    const [{source,match}]=matches;
    source.content=source.content.slice(0,match.index)+insert(match)+source.content.slice(match.index+match[0].length);
}

patch('regular-fixture.mjs', text => {
    const original='addRows(db, workspaces[2], categoryAccounts, 10000, categories)';
    assert.equal(text.split(original).length,2,'Expected exactly the original category seed call');
    const primarySource = "const source = count === 3000 ?";
    assert.equal(text.split(primarySource).length,2,'Expected the original main-workspace-only seeded sources');
    return text.replace(original,"addRows(db, workspaces[2], categoryAccounts, Number(process.env.FT_CATEGORY_DIAGNOSTIC_ROWS), categories)")
        .replace(primarySource,"const source = count === 3000 && categories.length === 0 ?");
});
const matches=[];
for (const source of sources) {
    for (const anchor of source.content.matchAll(/['"]category\.directory['"]/g)) {
        const from=Math.max(0,anchor.index-7500);
        const before=source.content.slice(from,anchor.index);
        const occurrences=[...before.matchAll(/\b10000\b/g)];
        const candidate=occurrences.at(-1);
        if (!candidate) continue;
        const local=before.slice(Math.max(0,candidate.index-2500),candidate.index);
        if (/['"]rows['"]/.test(local) && /\b1000\b/.test(local))
            matches.push({source,start:from+candidate.index,found:candidate[0]});
    }
}
if (matches.length!==1) {
    for (const source of sources) {
        const start=source.content.indexOf('category.directory');
        if (start>=0) console.error(source.name,source.content.slice(Math.max(0,start-2600),start+160));
    }
}
assert.equal(matches.length,1,'Expected a single category directory fixture cardinality assertion');
{
    const [{source,start,found}]=matches;
    source.content=source.content.slice(0,start)+'Number(process.env.FT_CATEGORY_DIAGNOSTIC_ROWS)'+
        source.content.slice(start+found.length);
}

once(/function cashCategoryDirectory\(([\w$]+)\) \{/g,
    match=>match[0]+' globalThis.ftCategoryRetention?.directory('+match[1]+');','compiled production category directory');
once(/function LedgerSnapshotAssembly\([^\n]*\) \{/g,
    match=>match[0]+' globalThis.ftCategoryRetention?.assembly(this);','compiled snapshot assembly constructor');
once(/function ledgerCacheText\(([\w$]+), ([\w$]+)\) \{/g,
    match=>match[0]+' globalThis.ftCategoryRetention?.encoder(() => ledgerCacheText('+match[1]+','+match[2]+'));',
    'compiled production format-1 encoder');

patch('regular-runtime.mjs', text => {
    const line="    appendFileSync(output, encoded + '\\n');";
    assert.equal(text.split(line).length,2);
    return text.replace(line,line+"\n    globalThis.ftCategoryRetention?.sample();");
});

patch('host.mjs',text => {
    assert.ok(text.includes("import { openStore as openProductionStore } from './production-host.mjs';"));
    const openLine='return openProductionStore(origin, createKey);';
    assert.equal(text.split(openLine).length,2);
    return text.replace(openLine,`const store = openProductionStore(origin, createKey);
        return globalThis.ftCategoryRetention?.store(store) ?? store;`) + `
import { request as productionRequest } from './production-host.mjs';
export async function request(origin, method, path, ...args) {
    const snapshot = method === 'GET' && path.startsWith('/api/v1/ledger/snapshot/pages?');
    if (snapshot) globalThis.ftCategoryRetention?.phase('request_snapshot');
    const result = await productionRequest(origin, method, path, ...args);
    if (snapshot) globalThis.ftCategoryRetention?.phase('snapshot_body_complete',
        typeof result.body === 'string' ? Buffer.byteLength(result.body) : 0);
    return result;
}
`;
});

for (const {name,content} of sources) writeFileSync(join(build,name),content);
copyFileSync(new URL('./category-snapshot-retention.mjs',import.meta.url),join(build,'category-snapshot-retention.mjs'));
