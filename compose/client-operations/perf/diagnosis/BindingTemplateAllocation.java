import com.finance.tracker.backend.CanonicalBindingRows;
import com.finance.tracker.backend.ReceiptWriteSetResultKt;
import com.finance.tracker.business.contracts.CashImportReceiptSection;
import com.finance.tracker.business.contracts.CashWriteSetIdentityDto;
import com.finance.tracker.business.contracts.ExactJsonElementSerializer;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import kotlinx.serialization.json.Json;
import kotlinx.serialization.json.JsonArray;
import kotlinx.serialization.json.JsonElement;
import kotlinx.serialization.json.JsonObject;

class BindingTemplateAllocation {
    private static final Json JSON = Json.Default;
    private static final String BINDINGS = "source_bindings";

    private static List<String> original(List<String> rows) {
        var items = new ArrayList<JsonElement>();
        for (var row : rows) {
            row.getBytes(StandardCharsets.UTF_8);
            items.add(JSON.parseToJsonElement(row));
        }
        var receipt = new LinkedHashMap<String, JsonElement>();
        for (String section : List.of("transactions", BINDINGS, "issues", "statement_account_mappings",
              "relations", "entries", "resolved_issue_ids", "retired_entry_ids")) {
            receipt.put(section, new JsonArray(section.equals(BINDINGS) ? items : List.of()));
        }
        var normalized = ReceiptWriteSetResultKt.receiptWriteSetResult(new JsonObject(receipt), "mutation_receipt_invalid");
        var strings = new ArrayList<String>();
        for (JsonElement normalizedRow : (JsonArray) normalized.get(BINDINGS)) {
            var value = JSON.encodeToString(ExactJsonElementSerializer.INSTANCE, normalizedRow);
            value.getBytes(StandardCharsets.UTF_8);
            strings.add(value);
        }
        return strings;
    }

    private static List<String> candidate(List<String> rows) {
        var candidate = CanonicalBindingRows.Candidate.Companion.forSection(CashImportReceiptSection.SOURCE_BINDINGS, 786432);
        if (candidate == null) throw new AssertionError("Serializer template was not enabled");
        for (var row : rows) if (!candidate.append(row)) throw new AssertionError("Canonical row did not qualify");
        return candidate.complete().getRows();
    }

    public static void main(String[] args) {
        var rows = new ArrayList<String>();
        for (int id=1; id<=8192; id++) {
            rows.add(JSON.encodeToString(CashWriteSetIdentityDto.Companion.serializer(),
                new CashWriteSetIdentityDto(Integer.toString(id), "1")));
        }
        var memory = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long thread = Thread.currentThread().threadId();
        long largestCandidate = 0;
        long smallestOriginal = Long.MAX_VALUE;
        for (int round = 0; round < 3; round++) {
            for (boolean template : List.of(false, true, true, false)) {
                long begin = memory.getThreadAllocatedBytes(thread);
                long start = System.nanoTime();
                var output = template ? candidate(rows) : original(rows);
                long allocation = memory.getThreadAllocatedBytes(thread) - begin;
                long elapsed = System.nanoTime() - start;
                if (!rows.equals(output)) throw new AssertionError("Identity bytes changed");
                System.out.printf("%s %d %d rows %d bytes %.3f ms%n", template ? "template" : "original",
                    round, output.size(), allocation, elapsed / 1_000_000.0);
                if (round > 0) {
                    if (template) largestCandidate = Math.max(largestCandidate, allocation);
                    else smallestOriginal = Math.min(smallestOriginal, allocation);
                }
            }
        }
        if (smallestOriginal - largestCandidate < 3_932_160) {
            throw new AssertionError("Insufficient allocation reduction for a real prefix measurement");
        }
    }
}
