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
    if (matches.length!==1) for (const source of sources.filter(item=>item.content.includes('directRows'))) {
        const start=source.content.indexOf('directRows');
        console.error(source.name,source.content.slice(Math.max(start-175,0),start+650));
    }
    assert.equal(matches.length,1,label);
    const [{source,match}]=matches;
    source.content=source.content.slice(0,match.index)+insert(match)+source.content.slice(match.index+match[0].length);
}

once(/if\s*\(\s*((?:this\.)?\$?directRows(?:_\d+)?)\s*\)/g,match=>
    'if (process.env.FT_ORDINARY_ROW_DECODER === "tree" ? false : '+match[1]+')',
    'ordinary compatible snapshot row selector');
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
