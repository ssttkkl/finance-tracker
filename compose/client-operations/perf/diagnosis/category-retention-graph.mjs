import assert from 'node:assert/strict';
import { readFileSync, writeFileSync } from 'node:fs';

const graph=JSON.parse(readFileSync(process.argv[2],'utf8'));
const {snapshot, nodes, edges, strings}=graph;
const nodeFields=snapshot.meta.node_fields;
const edgeFields=snapshot.meta.edge_fields;
const nodeTypes=snapshot.meta.node_types[nodeFields.indexOf('type')];
const edgeTypes=snapshot.meta.edge_types[edgeFields.indexOf('type')];
const nodeSize=nodeFields.length;
const edgeSize=edgeFields.length;
const index=Object.fromEntries(['type','name','self_size','edge_count'].map(key=>[key,nodeFields.indexOf(key)]));
const edgeIndex=Object.fromEntries(['type','name_or_index','to_node'].map(key=>[key,edgeFields.indexOf(key)]));
const offsets=new Int32Array(snapshot.node_count+1);
for (let node=0;node<snapshot.node_count;node++)
    offsets[node+1]=offsets[node]+nodes[node*nodeSize+index.edge_count]*edgeSize;
assert.equal(offsets.at(-1),edges.length);

function* outgoing(node) {
    for (let line=offsets[node];line<offsets[node+1];line+=edgeSize) {
        const type=edgeTypes[edges[line+edgeIndex.type]];
        const name=type==='element' || type==='hidden' ? edges[line+edgeIndex.name_or_index] : strings[edges[line+edgeIndex.name_or_index]];
        const to=edges[line+edgeIndex.to_node]/nodeSize;
        yield {type,name,to};
    }
}

const typeOf = node => nodeTypes[nodes[node*nodeSize+index.type]];
const bytesOf = node => nodes[node*nodeSize+index.self_size];
const nodeName = node => strings[nodes[node*nodeSize+index.name]];
const anchors=new Set();
for (let node=0;node<snapshot.node_count;node++) {
    for (const edge of outgoing(node)) if (edge.type==='property' && edge.name==='ftCategoryHeapAnchor') anchors.add(edge.to);
}
assert.equal(anchors.size,1,'Missing unique detached ledger anchor');
const fields=new Map([...outgoing([...anchors][0])].filter(edge=>edge.type==='property').map(({name,to})=>[name,to]));
const sections=['cashTransactions','cashTransactionComponents','cashEntries','cashEntryMembers'];
const rootNodes=sections.map(name=>{assert.ok(fields.has(name),name);return fields.get(name);});
assert.ok(fields.has('standaloneValues'));
const ownership=new Uint8Array(snapshot.node_count);
const forbiddenNode = new Set(['code','closure','synthetic','object shape','native']);
const internalEdges = new Set(['elements','properties','table','first','second','parent','actual']);

function visit(roots, bit) {
    const stack=[...roots];
    while (stack.length) {
        const node=stack.pop();
        if ((ownership[node]&bit)!==0 || forbiddenNode.has(typeOf(node))) continue;
        ownership[node]|=bit;
        for (const edge of outgoing(node)) {
            if ((edge.type==='property' && edge.name!=='__proto__') || edge.type==='element' ||
                edge.type==='internal' && internalEdges.has(edge.name)) stack.push(edge.to);
        }
    }
}

for (const [index,node] of rootNodes.entries()) visit([node],1<<index);
const nested=fields.get('standaloneValues');
const nestedRows=[...outgoing(nested)].filter(edge=>edge.type==='element').map(edge=>edge.to);
assert.equal(nestedRows.length,Number(process.argv[3]),'Missing standalone_values rows');
visit(nestedRows,16);

const newTotals=()=>({nodes:0,shallowBytes:0,stringNodes:0,stringBytes:0,slicedNodes:0,byType:{},scalarKinds:{}});
const data={sections:Object.fromEntries(sections.map(name=>[name,newTotals()])),shared:newTotals(),
    union:newTotals(),standaloneValues:newTotals(),stringSharing:{},jsonWrappers:{}};
const stringsByKind=new Map();
function scalarKind(node) {
    const value=nodeName(node);
    if (typeOf(node)!=='string') return typeOf(node);
    if (/^\d{4}-\d\d-\d\d(?:T| )/.test(value)) return 'date';
    if (/^-?(?:0|[1-9][0-9]*)\.\d+$/.test(value)) return 'decimal';
    if (/^\d+$/.test(value)) return 'digit-string';
    if (/^perf-entry-\d+$|^[a-f0-9]{8}-[a-f0-9-]{27}$/.test(value)) return 'identifier';
    return value ? 'other' : 'empty';
}
function add(total,node) {
    const type=typeOf(node);
    const size=bytesOf(node);
    total.nodes++;
    total.shallowBytes+=size;
    const perType=total.byType[type]??={nodes:0,bytes:0};
    perType.nodes++;
    perType.bytes+=size;
    if (type.includes('string')) {
        total.stringNodes++;
        total.stringBytes+=size;
        if (type==='sliced string') total.slicedNodes++;
        const kind=total.scalarKinds[scalarKind(node)]??={nodes:0,bytes:0};
        kind.nodes++;
        kind.bytes+=size;
    }
}
for (let node=0;node<ownership.length;node++) {
    const mask=ownership[node];
    const owningSections=mask&15;
    if (owningSections) {
        add(data.union,node);
        const type=typeOf(node);
        if (type==='string') {
            const kind=scalarKind(node);
            const bucket=stringsByKind.get(kind) ?? {names:new Set(),nodes:0,sharedNodes:0};
            bucket.nodes++;
            if ((owningSections&(owningSections-1))!==0) bucket.sharedNodes++;
            bucket.names.add(nodes[node*nodeSize+index.name]);
            stringsByKind.set(kind,bucket);
        }
        if (type==='object' && /(^|[.$])(JsonArray|JsonObject|JsonLiteral)$/.test(nodeName(node))) {
            const wrapper=data.jsonWrappers[nodeName(node)]??={nodes:0,bytes:0,backingNodes:new Set()};
            wrapper.nodes++;
            wrapper.bytes+=bytesOf(node);
            for (const edge of outgoing(node)) if (edge.type==='property' && /^content(?:_|$)/.test(edge.name))
                wrapper.backingNodes.add(edge.to);
        }
    }
    if (owningSections && (owningSections&(owningSections-1))!==0) add(data.shared,node);
    else if (owningSections) add(data.sections[sections[Math.log2(owningSections)]],node);
    if ((mask&16)!==0) add(data.standaloneValues,node);
}
for (const [kind,bucket] of stringsByKind)
    data.stringSharing[kind]={nodes:bucket.nodes,distinctContents:bucket.names.size,sharedNodes:bucket.sharedNodes};
for (const info of Object.values(data.jsonWrappers)) info.backingNodes=info.backingNodes.size;
assert.ok(data.union.nodes>Number(process.argv[3])*4,'Missing DTO payload edges');
writeFileSync(process.argv[4],JSON.stringify(data,null,2)+'\n');
