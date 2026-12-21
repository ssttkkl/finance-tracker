import {
  calculatePortfolioDisplay, prepareCashImportSnapshot, appendSnapshotPage,
  readCashLedgerPage, inspectCachedLedgerVersion,
} from "./FinanceTracker-cashImportWorker.mjs";

const internalError = { code: "internal_error" };

const operations = new Map([
  ["packJsonRequest", {
    run: async (payload) => {
      const body = typeof payload === "string" ? payload : payload?.body ?? "";
      const compress = typeof payload === "object" && payload?.compress === true;
      if (!compress || typeof CompressionStream === "undefined") {
        return { blob: new Blob([body], { type: "application/json" }), compressed: false };
      }
      const encoded = new Blob([body], { type: "application/json" });
      const compressed = await new Response(encoded.stream().pipeThrough(new CompressionStream("gzip"))).arrayBuffer();
      if (compressed.byteLength >= encoded.size) return { blob: encoded, compressed: false };
      return { blob: new Blob([compressed], { type: "application/json" }), compressed: true };
    },
    failure: internalError,
  }],
  ["investmentDisplay", { run: ({ portfolio, account, options }) => ({ body: calculatePortfolioDisplay(portfolio, account ?? null, options) }), failure: internalError }],
  ["inspectSnapshot", { run: ({ workspace, text }) => ({ version: inspectCachedLedgerVersion(workspace, text) }), failure: internalError }],
  ["appendSnapshotPage", {
    run: ({ workspace, text }) => appendSnapshotPage(workspace, text),
    failure: internalError,
  }],
  ["prepareSnapshot", { run: ({ workspace, text }) => prepareCashImportSnapshot(workspace, text), failure: internalError }],
  ["readLedgerPage", {
    run: ({ query, snapshot }) => ({ payload: readCashLedgerPage(query, snapshot ?? null) }),
    failure: ledgerFailure,
  }],
]);

self.onmessage = async ({ data }) => {
  const { requestId, operation, payload } = data ?? {};
  const handler = operations.get(operation);
  if (!Number.isSafeInteger(requestId) || requestId < 1 || !handler) {
    self.postMessage({ requestId });
    return;
  }
  try {
    const result = await handler.run(payload);
    self.postMessage({ requestId, result });
  } catch (error) {
    const { failure } = handler;
    const result = typeof failure === "function" ? failure(error) : failure;
    const failed = result === internalError
      ? { ...internalError, phase: operation, kind: safeErrorKind(error) }
      : result;
    self.postMessage({ requestId, result: failed });
  }
};

function ledgerFailure(error) {
  // Keep the phase and safe exception category, never input data or exception messages.
  return { payload: JSON.stringify({ code: "internal", phase: "ledger_query", kind: safeErrorKind(error) }) };
}

function safeErrorKind(error) {
  return error instanceof RangeError ? "range" : error instanceof TypeError ? "type" : "runtime";
}

self.postMessage({ ready: true });
