import re, sys
from pathlib import Path

module = Path(sys.argv[1])
code = module.read_text()
probe = Path(__file__).with_name("observe.mjs").read_text()

def at_once(original, replacement):
    global code
    assert code.count(original) == 1, original
    code = code.replace(original, replacement)

def inside(start, stop, original, replacement):
    global code
    first = code.index(start)
    last = code.index(stop, first + len(start))
    body = code[first:last]
    assert body.count(original) == 1, (start, original)
    code = code[:first] + body.replace(original, replacement) + code[last:]

at_once("function localCashImportBusinessPlan(files, source, input, previous, recordIds, requireActive, progress, now) {", probe + "\nfunction localCashImportBusinessPlan(files, source, input, previous, recordIds, requireActive, progress, now) {\n  stockReviewStart();")
at_once("  var preview = buildOwnedLocalCashImportPreviewSnapshot(source, prepared.context_1, operations.operations_1, operations.rows_1, now);", """
  stockReviewMark('prepared_source', stockReviewOwners(operations, ['operations', 'rows', 'candidateSets']), stockReviewOwners(prepared.context_1, ['facts', 'values', 'components', 'relations', 'funding']));
  var preview = buildOwnedLocalCashImportPreviewSnapshot(source, prepared.context_1, operations.operations_1, operations.rows_1, now);
  stockReviewMark('overlaid_graph', stockReviewOwners(preview, ['facts', 'values', 'components', 'edges', 'funding', 'parentOps', 'entryPublic']));
""")
at_once("  var plan = completeLocalCashImportPreviewPlan(source, prepared, preview, proposals, files, choices, previous, operations.candidateSets_1);", """
  stockReviewMark('relations_discovered', { proposals: stockReviewSize(proposals), seeds: stockReviewSize(seeds) });
  var plan = completeLocalCashImportPreviewPlan(source, prepared, preview, proposals, files, choices, previous, operations.candidateSets_1);
  stockReviewMark('preview_ready', stockReviewPlan(plan));
""")
at_once("  var frozen = freezeLocalCashImportPreviewPlan_0(plan, workspace);", """
  stockReviewMark('freeze_start', stockReviewPlan(plan));
  var frozen = freezeLocalCashImportPreviewPlan_0(plan, workspace);
  stockReviewMark('freeze_end');
""")
inside("function calculateImportPlan(", "function buildLocalCashImportBusinessPlan$lambda", "  return new CalculatedImportPlan(plan, frozen, changes);", """
  stockReviewMark('write_set_ready', stockReviewOwners(changes, ['transactions', 'sourceBindings', 'entries', 'relations', 'relationGroups', 'issues']));
  return new CalculatedImportPlan(plan, frozen, changes);
""")
presentation = re.search(r"protoOf\(CashImportPreviewPresentationRules\)\.present_[^\n]+ = function", code).group()
inside(presentation, "\n};", "  var items = ", """
  stockReviewMark('render_projections_start', { projections: stockReviewSize(projections), groups: stockReviewSize(groups), failures: stockReviewSize(failures) });
  var items = """)
inside(presentation, "\n};", "  var monthlySource = ", """
  stockReviewMark('render_items_complete', { items: stockReviewSize(items), details: stockReviewSize(details), detailValues: stockReviewSize(detailValues), entryTargets: stockReviewSize(entryTargets) });
  var monthlySource = """)
inside("function writeCashImportReviewConclusion$writeField(", "\nfunction ConclusionAsciiChunks", "  writeCanonicalConclusion(value(), output);", """
  stockReviewBeginSort(key);
  var observedValue = value();
  stockReviewEndSort();
  writeCanonicalConclusion(observedValue, output);
  stockReviewMark('conclusion_field_written', { field: key });
""")
inside("function conclusionText(value)", "\nfunction ConclusionWriteCollection", "  return this_0.toString();", """
  var sortText = this_0.toString();
  stockReviewObserveKey(value, sortText);
  return sortText;
""")
module.write_text(code)
