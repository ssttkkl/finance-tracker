import { calculatePortfolioDisplay } from "./FinanceTracker-cashImportWorker.mjs";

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
  }],
  ["investmentDisplay", { run: ({ portfolio, account, options }) => ({ body: calculatePortfolioDisplay(portfolio, account ?? null, options) }) }],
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
    self.postMessage({ requestId, result: { code: "internal_error", phase: operation, kind: safeErrorKind(error) } });
  }
};

function safeErrorKind(error) {
  return error instanceof RangeError ? "range" : error instanceof TypeError ? "type" : "runtime";
}

self.postMessage({ ready: true });
