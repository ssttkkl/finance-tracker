var stockReviewObserve;
var stockReviewSort;
var stockReviewReadFile;

function stockReviewStart() {
  if (process.argv[2] !== 'import' || process.argv[3] !== 'review' || process.env.FT_STOCK_REVIEW_PROBE !== '1') return;
  stockReviewObserve = true;
  stockReviewReadFile = process.getBuiltinModule('node:fs').readFileSync;
}

function stockReviewSize(value) {
  return value?.get_size_woubt6_k$?.() ?? (Array.isArray(value) ? value.length : value instanceof Map ? value.size : null);
}

function stockReviewOwners(owner, fields) {
  return Object.fromEntries(fields.map(field => [field, stockReviewSize(owner?.[field + '_1'])]));
}

function stockReviewPlan(plan) {
  return Object.fromEntries(
    ['operations', 'row_decisions', 'items', 'monthly_source', 'item_details', 'detail_values', 'entry_targets',
      'processing_details', 'relation_groups', 'source_candidate_sets']
      .map(field => [field, stockReviewSize(plan.get_wei43m_k$(field))])
  );
}

function stockReviewMark(phase, ...owners) {
  if (!stockReviewObserve) return;
  const { rss, heapUsed, heapTotal, external, arrayBuffers } = process.memoryUsage();
  const status = /VmHWM:\s+(\d+) kB/.exec(stockReviewReadFile('/proc/self/status', 'utf8'));
  const kernelPeak = status ? Number(status[1]) * 1024 : null;
  process.stderr.write('ft-stock-review ' + JSON.stringify({
    phase, ms: performance.now(), rss, heapUsed, heapTotal, external, arrayBuffers, kernelPeak, owners,
  }) + '\n');
}

function stockReviewBeginSort(field) {
  if (!stockReviewObserve || !['items', 'rows', 'processing', 'operations', 'groups'].includes(field)) return;
  stockReviewMark('sort_start', { field });
  stockReviewSort = {
    field, count: 0, bytes: 0, max: 0, prefixBytes: [0, 0, 0], capped: 0,
    buckets: Array.from({ length: 3 }, () => new Map()),
    fields: Array.from({ length: 3 }, () => new Set()),
  };
}

function stockReviewObserveKey(value, text) {
  const s = stockReviewSort;
  if (!s || text.charCodeAt(0) !== 123) return;
  const peek = key => value.get_6bo4tg_k$?.(key) != null;
  if (!(s.field === 'items' ? peek('detail') && peek('anticipated_state')
    : s.field === 'operations' ? peek('parent') && peek('candidates') && peek('row_refs')
    : s.field === 'groups' ? peek('selected_candidate')
    : peek('row_ref') && peek('planned_action'))) return;
  s.count++;
  s.bytes += text.length;
  s.max = Math.max(s.max, text.length);
  let quoted = false, escaped = false, level = 0, fieldCount = 0, fieldStart = 1, hash = 0x811c9dc5;
  const cap = Math.min(text.length, 16 * 1024);
  for (let i = 0; i < cap; i++) {
    const ch = text.charCodeAt(i);
    hash = Math.imul(hash ^ ch, 16777619);
    if (quoted) {
      if (escaped) escaped = false;
      else if (ch === 92) escaped = true;
      else if (ch === 34) quoted = false;
    } else if (ch === 34) quoted = true;
    else if (ch === 123 || ch === 91) level++;
    else if (ch === 125 || ch === 93) level--;
    if (!quoted && (ch === 44 && level === 1 || ch === 125 && level === 0)) {
      const names = s.fields[fieldCount];
      if (names.size < 16) {
        const colon = text.indexOf('":', fieldStart);
        if (colon >= fieldStart && colon - fieldStart <= 64) names.add(text.slice(fieldStart + 1, colon));
      }
      fieldStart = i + 1;
      const buckets = s.buckets[fieldCount];
      buckets.set(hash, (buckets.get(hash) ?? 0) + 1);
      s.prefixBytes[fieldCount++] += i + 1;
      if (fieldCount === 3 || level === 0) return;
    }
  }
  s.capped++;
}

function stockReviewEndSort() {
  if (!stockReviewSort) return;
  const { field, count, bytes, max, capped, buckets, prefixBytes, fields } = stockReviewSort;
  const distribution = buckets.map(map => {
    let largest = 0, tiedBuckets = 0, tiedRows = 0;
    for (const size of map.values()) {
      largest = Math.max(largest, size);
      if (size > 1) { tiedBuckets++; tiedRows += size; }
    }
    return { buckets: map.size, largest, tiedBuckets, tiedRows };
  });
  stockReviewSort = undefined;
  stockReviewMark('sort_end', { field, count, bytes, max, capped, prefixBytes, distribution, topFields: fields.map(set => [...set]) });
}
