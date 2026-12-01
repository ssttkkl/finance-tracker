from pathlib import Path
import sys
lib=Path(sys.argv[1])
def modify(file, replacements):
    path=lib/file
    s=path.read_text()
    for old,new in replacements:
        assert s.count(old)==1, (file,old,s.count(old))
        s=s.replace(old,new,1)
    path.write_text(s)
def mark(phase, args=''):
    return f"globalThis.ftReviewScalar?.('{phase}'{', '+args if args else ''});"
def before(anchor, phase, args=''):
    return anchor, mark(phase,args)+'\n  '+anchor
def after(anchor, phase, args=''):
    return anchor, anchor+'\n  '+mark(phase,args)
modify('FinanceTracker-business-domain.mjs', [
    before('var frozen = freezeLocalCashImportPreviewPlan_0(plan, workspace);','freeze:start'),
    after('var frozen = freezeLocalCashImportPreviewPlan_0(plan, workspace);','freeze:return'),
    before('var changes = buildLocalCashImportWriteSet(source, files, sources, frozen, tmp, get_jsonArray(tmp1_elvis_lhs == null ? empty : tmp1_elvis_lhs), true);','writes:start'),
    before('return new CalculatedImportPlan(plan, frozen, changes);','writes:return'),
    ('  writeCanonicalConclusion(value(), output);\n}', """  globalThis.ftReviewField?.(key, true);
  var tracedNormalizedValue = value();
  globalThis.ftReviewField?.(key, false);
  writeCanonicalConclusion(tracedNormalizedValue, output);
  globalThis.ftReviewScalar?.('field:consumed', null, key);
}"""),
    ('    getValue(fields, item)();\n','    '+mark('ordered-field:start','null, item')+'\n    getValue(fields, item)();\n    '+mark('ordered-field:return','null, item')+'\n'),
    ('  return asciiConclusionSortKey(toString(canonicalConclusion(value)));',
     '  var tracedKey = asciiConclusionSortKey(toString(canonicalConclusion(value)));\n  globalThis.ftReviewKey?.(tracedKey.length);\n  return tracedKey;'),
])
modify('FinanceTracker-client-operations.mjs', [
    after('function encodeCashImportRequest(request) {','request:start'),
    after('var full = this_0.encodeToString_k0apqx_k$(tmp$ret$1, request);','request:full-string','full.length'),
    after('var withoutDefaults = this_3.encodeToString_k0apqx_k$(tmp$ret$4, request);','request:omit-defaults-string','withoutDefaults.length'),
    ('return new CashImportCalculation(prepared.plan_1, prepared.confirmedReview_uuxfo7_k$(), request, prepared.previousReviewFor_1, prepared.previewContext_1, body);',
     mark('conclusion:start','body?.length')+'\n  var tracedConclusion = prepared.confirmedReview_uuxfo7_k$();\n  '+mark('conclusion:return')+'\n  return new CashImportCalculation(prepared.plan_1, tracedConclusion, request, prepared.previousReviewFor_1, prepared.previewContext_1, body);'),
    before('tmp$ret$2.stage_5rkkg9_k$(this.review5__1.reads_1, workspace);','display:start'),
    after('tmp$ret$2.stage_5rkkg9_k$(this.review5__1.reads_1, workspace);','display:return'),
    after('var next = tmp_17;\n          if (this.publishDisplay3__1) {','history:ready','next?.review_1?.length'),
    before('suspendResult = tmp$ret$4.publish_l2c93h_k$(next, this.evaluatedAt1__1, this);','publish:start'),
])
modify('host.mjs', [
    before("if (reviewed) request = request.toWellFormed();",'envelope:wellformed-start','reviewed ? request.length : null'),
    after("if (reviewed) request = request.toWellFormed();",'envelope:wellformed-return'),
    before("const bytes = Buffer.byteLength(canonical, 'utf8') - token.length + 2 + escapedJsonStringBytes(request);",'envelope:length-start'),
    after("const bytes = Buffer.byteLength(canonical, 'utf8') - token.length + 2 + escapedJsonStringBytes(request);",'envelope:length-return','bytes'),
    ('    return sealStateChunks(key, aad, bytes, chunks(), !reviewed);',
     "    var tracedCiphertext = sealStateChunks(key, aad, bytes, chunks(), !reviewed);\n    "+mark('envelope:encrypted','tracedCiphertext.length')+'\n    return tracedCiphertext;'),
    before('statement.run(server, slot, wrapped, payload);','sqlite:large-bind-start','payload.length'),
    after('statement.run(server, slot, wrapped, payload);','sqlite:large-bind-return','payload.length'),
])
# Generic SQLite bindings occur on every displayed block. Emit only the original wide representations.
h=lib/'host.mjs'
s=h.read_text()
for phase in ('sqlite:large-bind-start','sqlite:large-bind-return'):
    s=s.replace(mark(phase,'payload.length'),"if (payload.length >= 1048576) "+mark(phase,'payload.length'))
h.write_text(s)
