import assert from "node:assert/strict";
import { test } from "node:test";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";

test("the browser worker entry is a valid ES module", () => {
  const entry = new URL("../../../webApp/src/wasmJsMain/worker/entry.mjs", import.meta.url);
  execFileSync(process.execPath, ["--check", fileURLToPath(entry)]);
});

test("compute requests correlate replies and keep pooled and ledger workers isolated", async () => {
  const workers = [];
  class WorkerStub {
    constructor() {
      workers.push(this);
      this.messages = [];
    }
    ready() {
      this.onmessage({ data: { ready: true } });
    }
    postMessage(message) {
      this.messages.push(message);
      this.message = message;
    }
    complete(result = this.message.payload, requestId = this.message.requestId) {
      if (!this.terminated) this.onmessage({ data: { requestId, result } });
    }
    terminate() {
      this.terminated = true;
    }
  }

  const originalWorker = globalThis.Worker;
  globalThis.Worker = WorkerStub;
  try {
    const client = await import("../../../webApp/src/wasmJsMain/worker/client.mjs");
    for (const name of ["startFile", "startPreview", "openCachedPreview", "freezeConfirmation",
      "assembleArchive", "inspectBatch", "encodeSubmission", "rebaseImport"]) {
      assert.equal(name in client, false, name);
    }
    const { createCashLedgerClient, inspectSnapshot } = client;
    const start = (text) => inspectSnapshot("workspace", text);
    const capture = start("initial");
    workers[0].ready();
    assert.deepEqual(workers[0].message, { requestId: 1, operation: "inspectSnapshot",
      payload: { workspace: "workspace", text: "initial" } });
    workers[0].ready();
    assert.equal(workers[0].messages.length, 1);
    workers[0].complete({ version: "8" });
    assert.deepEqual(await capture.result, { version: "8" });

    const first = start("first");
    const finishedRequest = workers[0].message.requestId;
    workers[0].complete();
    assert.equal((await first.result).text, "first");

    const second = start("second");
    first.cancel();
    workers[0].complete({ text: "late" }, finishedRequest);
    workers[0].complete();
    assert.equal((await second.result).text, "second");

    const cancelled = start("cancelled");
    cancelled.cancel();
    await assert.rejects(cancelled.result, /cash_import_worker_failed/);
    assert.equal(workers[0].terminated, true);

    const retry = start("retry");
    assert.equal(workers[1].message, undefined);
    workers[1].ready();
    workers[1].complete();
    assert.equal((await retry.result).text, "retry");

    const snapshot = '{"ledgerSeq":"9007199254740993"}';
    const ledger = createCashLedgerClient();
    const firstPage = ledger.page("first", snapshot);
    workers[2].ready();
    assert.equal(workers[2].message.operation, "readLedgerPage");
    assert.deepEqual(workers[2].message.payload, { query: "first", snapshot });
    workers[2].complete({ payload: "{}" });
    await firstPage.result;
    const nextPage = ledger.page("next");
    assert.equal(workers[2].message.payload.snapshot, undefined);
    workers[2].complete({ payload: "{}" });
    await nextPage.result;
    const pendingPage = ledger.page("close");
    const independent = start("independent");
    const replacementLedger = createCashLedgerClient();
    const replacementPage = replacementLedger.page("another workspace", "{}");
    ledger.close();
    await assert.rejects(pendingPage.result, /cash_import_worker_failed:closed/);
    assert.equal(workers[2].terminated, true);
    workers[2].onmessage({ data: { requestId: workers[2].message.requestId, result: { payload: "retired" } } });
    workers[3].ready();
    workers[3].complete({ payload: "current" });
    assert.deepEqual(await replacementPage.result, { payload: "current" });
    replacementLedger.close();

    workers[1].complete();
    assert.equal((await independent.result).text, "independent");

    const badReply = start("bad reply");
    workers[1].complete("unexpected", workers[1].message.requestId + 1);
    await assert.rejects(badReply.result, /cash_import_worker_failed:response_contract/);
  } finally {
    globalThis.Worker = originalWorker;
  }
});

test("ledger details reuse the same scoped compute slot as pages", async () => {
  const workers = [];
  class WorkerStub {
    constructor() { workers.push(this); }
    postMessage(message) { this.message = message; }
    terminate() {}
  }
  const original = globalThis.Worker;
  globalThis.Worker = WorkerStub;
  try {
    const { createCashLedgerClient } = await import("../../../webApp/src/wasmJsMain/worker/client.mjs");
    const ledger = createCashLedgerClient();
    const worker = workers.at(-1);
    worker.onmessage({ data: { ready: true } });
    const page = ledger.page("page", "snapshot");
    worker.onmessage({ data: { requestId: worker.message.requestId, result: { payload: "page" } } });
    await page.result;
    const details = ledger.read("record", null);
    assert.equal(workers.length, 1);
    assert.deepEqual(worker.message, { requestId: 2, operation: "readLedgerPage", payload: { query: "record", snapshot: null } });
    worker.onmessage({ data: { requestId: 2, result: { payload: "record" } } });
    assert.deepEqual(await details.result, { payload: "record" });
    ledger.close();
  } finally { globalThis.Worker = original; }
});

test("request compression keeps its explicit flag", async () => {
  const workers = [];
  class WorkerStub {
    constructor() { workers.push(this); this.messages = []; }
    postMessage(message) { this.messages.push(message); this.message = message; }
    ready() { this.onmessage({ data: { ready: true } }); }
    complete(result = this.message.payload) { this.onmessage({ data: { requestId: this.message.requestId, result } }); }
    terminate() {}
  }
  const original = globalThis.Worker;
  globalThis.Worker = WorkerStub;
  try {
    const { packJsonRequest } = await import("../../../webApp/src/wasmJsMain/worker/client.mjs");
    const packed = packJsonRequest('{"a":1}', true);
    workers[0].ready();
    assert.deepEqual(workers[0].message, { requestId: 1, operation: "packJsonRequest",
      payload: { body: '{"a":1}', compress: true } });
    workers[0].complete({ blob: new Blob(["compressed"]), compressed: true });
    assert.equal((await packed.result).compressed, true);
    const identity = packJsonRequest('{"a":1}');
    workers[0].complete({ blob: new Blob(["plain"]), compressed: false });
    assert.equal((await identity.result).compressed, false);
    assert.deepEqual(workers[0].message.payload, { body: '{"a":1}', compress: false });

  } finally { globalThis.Worker = original; }
});
