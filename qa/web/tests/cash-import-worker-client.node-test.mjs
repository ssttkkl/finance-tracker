import assert from "node:assert/strict";
import { test } from "node:test";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";

test("the browser worker entry is a valid ES module", () => {
  const entry = new URL("../../../compose/webApp/src/wasmJsMain/worker/entry.mjs", import.meta.url);
  execFileSync(process.execPath, ["--check", fileURLToPath(entry)]);
});

test("compute requests correlate replies and discard cancelled workers", async () => {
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
    const client = await import("../../../compose/webApp/src/wasmJsMain/worker/client.mjs");
    for (const name of ["startFile", "startPreview", "openCachedPreview", "freezeConfirmation",
      "assembleArchive", "inspectBatch", "encodeSubmission", "rebaseImport", "createCashLedgerClient",
      "createSnapshotReader", "inspectSnapshot", "prepareSnapshot"]) {
      assert.equal(name in client, false, name);
    }
    const start = text => client.packJsonRequest(text);
    const capture = start("initial");
    workers[0].ready();
    assert.deepEqual(workers[0].message, { requestId: 1, operation: "packJsonRequest",
      payload: { body: "initial", compress: false } });
    workers[0].ready();
    assert.equal(workers[0].messages.length, 1);
    workers[0].complete({ version: "8" });
    assert.deepEqual(await capture.result, { version: "8" });

    const first = start("first");
    const finishedRequest = workers[0].message.requestId;
    workers[0].complete();
    assert.equal((await first.result).body, "first");

    const second = start("second");
    first.cancel();
    workers[0].complete({ text: "late" }, finishedRequest);
    workers[0].complete();
    assert.equal((await second.result).body, "second");

    const cancelled = start("cancelled");
    cancelled.cancel();
    await assert.rejects(cancelled.result, /cash_import_worker_failed/);
    assert.equal(workers[0].terminated, true);

    const retry = start("retry");
    assert.equal(workers[1].message, undefined);
    workers[1].ready();
    workers[1].complete();
    assert.equal((await retry.result).body, "retry");

    const badReply = start("bad reply");
    workers[1].complete("unexpected", workers[1].message.requestId + 1);
    await assert.rejects(badReply.result, /cash_import_worker_failed:response_contract/);
  } finally {
    globalThis.Worker = originalWorker;
  }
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
    const { packJsonRequest } = await import("../../../compose/webApp/src/wasmJsMain/worker/client.mjs");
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
