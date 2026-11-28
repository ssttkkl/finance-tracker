import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

let snapshot;
try {
    snapshot = JSON.parse(readFileSync(process.argv[2], 'utf8'));
} catch {
    throw new Error('Could not read the private V8 heap graph');
}
const { nodes, edges, strings } = snapshot;
const { node_fields: nodeFields, edge_fields: edgeFields, node_types: nodeTypes, edge_types: edgeTypes } = snapshot.snapshot.meta;
const width = nodeFields.length;
const edgeWidth = edgeFields.length;
const n = nodes.length / width;
const typeAt = nodeFields.indexOf('type');
const nameAt = nodeFields.indexOf('name');
const bytesAt = nodeFields.indexOf('self_size');
const countAt = nodeFields.indexOf('edge_count');
const edgeTypeAt = edgeFields.indexOf('type');
const edgeToAt = edgeFields.indexOf('to_node');
assert.ok([typeAt, nameAt, bytesAt, countAt, edgeTypeAt, edgeToAt].every(index => index >= 0));
const weak = edgeTypes[edgeTypeAt].indexOf('weak');
assert.ok(weak >= 0);
const starts = new Uint32Array(n + 1);
for (let i = 0; i < n; i++) starts[i + 1] = starts[i] + nodes[i * width + countAt] * edgeWidth;
assert.equal(starts[n], edges.length);
const outgoing = (edge) => edges[edge + edgeToAt] / width;
const strong = (edge) => edges[edge + edgeTypeAt] !== weak;

// Roots and dominators use V8's strong edges. The snapshot's synthetic root is node zero.
const visited = new Uint8Array(n);
const orders = [];
const stack = [0];
const cursors = [starts[0]];
visited[0] = 1;
while (stack.length) {
    const i = stack.length - 1;
    const here = stack[i];
    const e = cursors[i];
    if (e === starts[here + 1]) {
        orders.push(here);
        stack.pop();
        cursors.pop();
        continue;
    }
    cursors[i] += edgeWidth;
    if (!strong(e)) continue;
    const next = outgoing(e);
    if (visited[next]) continue;
    visited[next] = 1;
    stack.push(next);
    cursors.push(starts[next]);
}
orders.reverse();
const predecessorStarts = new Uint32Array(n + 1);
const rank = new Uint32Array(n);
for (const [position, here] of orders.entries()) {
    rank[here] = position;
    for (let e = starts[here]; e < starts[here + 1]; e += edgeWidth)
        if (strong(e)) predecessorStarts[outgoing(e) + 1]++;
}
for (let i = 0; i < n; i++) predecessorStarts[i + 1] += predecessorStarts[i];
const fill = predecessorStarts.slice();
const predecessors = new Uint32Array(fill[n]);
for (const here of orders) for (let e = starts[here]; e < starts[here + 1]; e += edgeWidth)
    if (strong(e)) predecessors[fill[outgoing(e)]++] = here;
const idom = new Int32Array(n).fill(-1);
idom[0] = 0;
function common(a, b) {
    while (a !== b) {
        while (rank[a] > rank[b]) a = idom[a];
        while (rank[b] > rank[a]) b = idom[b];
    }
    return a;
}
let changed;
do {
    changed = false;
    for (let j = 1; j < orders.length; j++) {
        const node = orders[j];
        let known = -1;
        for (let p = predecessorStarts[node]; p < predecessorStarts[node + 1]; p++) {
            const parent = predecessors[p];
            if (idom[parent] === -1) continue;
            known = known === -1 ? parent : common(known, parent);
        }
        if (idom[node] !== known) {
            idom[node] = known;
            changed = true;
        }
    }
} while (changed);
const retained = Float64Array.from({ length: n }, (_, i) => nodes[i * width + bytesAt]);
for (let j = orders.length - 1; j > 0; j--) {
    const node = orders[j];
    retained[idom[node]] += retained[node];
}

// No raw node names, property values, credentials, or financial fields leave the runner.
const allowed = new Set(['(GC roots)', '(Stack roots)', '(Handle scope)', '(Global handles)', 'system / Context',
    'Object', 'Array', 'ArrayList', 'Map', 'LinkedHashMap', 'HashMap', 'InternalHashMap', 'SingletonList',
    'ArrayBuffer', 'Buffer', 'Uint8Array', 'Pair', 'Long', 'Instant', 'CashAmount', 'CashNumericRepresentation',
    'JsonObject', 'JsonArray', 'JsonLiteral', 'LedgerSnapshotDto', 'LedgerFactsDto', 'LedgerCashEntryFactDto',
    'LedgerCashEntryMemberFactDto', 'LedgerCashTransactionFactDto', 'LedgerCashComponentFactDto',
    'LedgerSourceBindingFactDto', 'CashLedgerOperations', 'LocalCashLedgerQuery', 'LocalCashProjectionViews',
    'LocalCashLedgerEntry', 'CashProjection', 'CashProjectionFact', 'CashProjectionRelation', 'RelationList',
    'CashFilterOptionsDto', 'CashCategoryDto', 'CashEconomicTypeFilterOptionDto']);
const nameOf = (node) => strings[nodes[node * width + nameAt]];
const shallow = (node) => nodes[node * width + bytesAt];
function label(node) {
    const type = nodeTypes[typeAt][nodes[node * width + typeAt]];
    const name = nameOf(node);
    return ['object', 'synthetic', 'native', 'array', 'hidden'].includes(type) && allowed.has(name) ? name : type;
}
const edgeNameAt = edgeFields.indexOf('name_or_index');
const property = edgeTypes[edgeTypeAt].indexOf('property');
const edgeName = (edge) => edges[edge + edgeTypeAt] === property ? strings[edges[edge + edgeNameAt]] : null;
function properties(node) {
    const result = [];
    for (let edge = starts[node]; edge < starts[node + 1]; edge += edgeWidth) {
        const key = edgeName(edge);
        if (key !== null) result.push([key, outgoing(edge)]);
    }
    return result;
}
const anchors = new Set();
for (const node of orders) {
    for (let edge = starts[node]; edge < starts[node + 1]; edge += edgeWidth) {
        if (edgeName(edge) === '__ftCashQueryRetention') anchors.add(outgoing(edge));
    }
}
assert.equal(anchors.size, 1);
const roots = new Map(properties([...anchors][0]));
const query = roots.get('strongQuery'), ledger = roots.get('strongSnapshot');
assert.equal(label(query), 'CashLedgerOperations');
assert.equal(label(ledger), 'LedgerSnapshotDto');

const owners = new Uint8Array(n);
for (const node of orders) owners[node] = node === query ? 1 : node === ledger ? 2 : owners[idom[node]];
function pathToRoot(start, stop) {
    const result = [];
    for (let node = start; result.length < 20; node = idom[node]) {
        result.push(label(node));
        if (node === stop) break;
    }
    return result.reverse();
}
function group(root, owner) {
    const totals = new Map();
    for (const node of orders) {
        if (owners[node] !== owner) continue;
        const type = label(node);
        const row = totals.get(type) ?? { type, count: 0, shallowBytes: 0, maxRetainedBytes: 0 };
        row.count++;
        row.shallowBytes += shallow(node);
        if (retained[node] > row.maxRetainedBytes) {
            row.maxRetainedBytes = retained[node];
            row.dominatorPath = pathToRoot(node, root);
        }
        totals.set(type, row);
    }
    return { shallowBytes: shallow(root), dominatedBytes: retained[root],
        groups: [...totals.values()].sort((a, b) => b.shallowBytes - a.shallowBytes) };
}

const fields = new Set(['snapshot', 'query', 'facts', 'renderer', 'entries', 'accounts', 'categories', 'parts', 'relations',
    'funding', 'issues', 'pending', 'categoryCache', 'options', 'projection', 'entry', 'memberIds', 'members',
    'economicRootIds', 'compositions', 'primaryRecord', 'netAmount', 'stableSourceKey']);
const ownersToInspect = new Set(['CashLedgerOperations', 'LocalCashLedgerQuery', 'LocalCashProjectionViews',
    'LocalCashLedgerEntry', 'CashProjection', 'CashProjectionFact']);
const outgoingFields = new Map();
for (const node of orders) {
    if (owners[node] !== 1 || !ownersToInspect.has(label(node))) continue;
    for (const [key, target] of properties(node)) {
        const field = key.replace(/_\d+$/, '');
        if (!fields.has(field)) continue;
        const type = label(node);
        const id = type + '.' + field;
        const row = outgoingFields.get(id) ?? { type, field, references: 0, targets: new Set() };
        row.references++;
        row.targets.add(target);
        outgoingFields.set(id, row);
    }
}
const references = [...outgoingFields.values()].map(({ targets, ...row }) => ({ ...row, uniqueTargets: targets.size,
    sharedSnapshotRoot: targets.has(ledger),
    distinctTargetShallowBytes: [...targets].reduce((sum, node) => sum + shallow(node), 0),
    queryOwnedTargets: [...targets].filter((node) => owners[node] === 1).length,
    distinctTargetTypes: [...new Set([...targets].map(label))].sort(),
})).sort((a, b) => b.distinctTargetShallowBytes - a.distinctTargetShallowBytes);
console.log(JSON.stringify({
    reachable: orders.length, nodes: n, queryPrivate: group(query, 1),
    snapshotPrivate: group(ledger, 2), queryReferences: references,
}, null, 2));
