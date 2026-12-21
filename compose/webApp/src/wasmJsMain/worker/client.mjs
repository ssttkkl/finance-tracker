let idleWorker;

const startupTimeoutMs = 30_000;

function createWorker({ name = "", onIdle, onClose } = {}) {
  const url = new URL("./assets/__ASSET_VERSION__/entry.mjs", import.meta.url);
  url.hash = name;
  const worker = new Worker(url, { type: "module" });
  let pending;
  let ready = false;
  let closed = false;
  let sequence = 0;
  let completedRequestId = 0;
  const startupTimeout = setTimeout(() => fail("startup_timeout"), startupTimeoutMs);
  const slot = {
    start(operation, payload, resultType = "object") {
      if (closed || pending) throw new Error("cash_import_worker_failed");
      let request;
      const result = new Promise((resolve, reject) => {
        request = { message: { requestId: ++sequence, operation, payload }, resultType, resolve, reject };
        pending = request;
        if (ready) send();
      });
      return {
        result,
        cancel() {
          if (pending === request) fail("cancelled");
        },
      };
    },
    close: fail,
  };

  function send() {
    try {
      worker.postMessage(pending.message);
    } catch {
      fail("request_transfer");
    }
  }

  function fail(phase = "closed") {
    if (closed) return;
    closed = true;
    clearTimeout(startupTimeout);
    onClose?.(slot);
    worker.terminate();
    const request = pending;
    pending = undefined;
    request?.reject(new Error("cash_import_worker_failed:" + phase));
  }

  worker.onmessage = ({ data }) => {
    if (closed) return;
    if (data?.ready === true) {
      if (ready) return;
      ready = true;
      clearTimeout(startupTimeout);
      if (pending) send();
      return;
    }
    const requestId = data?.requestId;
    if (Number.isSafeInteger(requestId) && requestId > 0 && requestId <= completedRequestId) return;
    if (!pending || requestId !== pending.message.requestId ||
      data.result == null || typeof data.result !== pending.resultType) {
      fail("response_contract");
      return;
    }
    const request = pending;
    pending = undefined;
    completedRequestId = requestId;
    onIdle?.(slot);
    request.resolve(data.result);
  };
  worker.onerror = (event) => {
    event.preventDefault();
    fail(ready ? "execution" : "startup");
  };
  worker.onmessageerror = () => fail("response_transfer");
  return slot;
}

function start(operation, payload, resultType) {
  const slot = idleWorker;
  idleWorker = undefined;
  return (slot ?? createImportWorker()).start(operation, payload, resultType);
}

function createImportWorker() {
  return createWorker({
    onIdle(slot) {
      if (idleWorker) slot.close();
      else idleWorker = slot;
    },
    onClose(slot) {
      if (idleWorker === slot) idleWorker = undefined;
    },
  });
}

export function packJsonRequest(body, compress = false) {
  return start("packJsonRequest", { body, compress });
}

export function investmentDisplay(portfolio, account, options) {
  return start("investmentDisplay", { portfolio, account, options });
}

export function inspectSnapshot(workspace, text) {
  return start("inspectSnapshot", { workspace, text });
}

export function prepareSnapshot(workspace, text) {
  return start("prepareSnapshot", { workspace, text });
}

export function createSnapshotReader() {
  const slot = createWorker({ name: "ledger-snapshot" });
  return {
    append: (workspace, text) => slot.start("appendSnapshotPage", { workspace, text }),
    close: slot.close,
  };
}

export function createCashLedgerClient() {
  const slot = createWorker({ name: "cash-ledger" });
  const read = (query, snapshot) => slot.start("readLedgerPage", { query, snapshot });
  return {
    page: read,
    read,
    close: slot.close,
  };
}

try {
  idleWorker = createImportWorker();
} catch {
  // Retry construction on the next request.
}
