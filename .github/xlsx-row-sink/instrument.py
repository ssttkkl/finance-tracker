from pathlib import Path
import sys
p=Path(sys.argv[1]);s="import { traceCashPhase as prepTrace } from './host.mjs';\n"+p.read_text()
def rewrite(tag,changes):
 global s
 a=s.index('protoOf($'+tag+'COROUTINE$).doResume')
 b=s.index('\nfunction ',a)
 block=s[a:b]
 for old,new in changes:
  assert old in block,(tag,old)
  block=block.replace(old,new,1)
 s=s[:a]+block+s[b:]
rewrite('appendFiles',[
 ('suspendResult = this.source3__1.read_1(this);', "prepTrace('capture_read_start');\n          suspendResult = this.source3__1.read_1(this);"),
 ('suspendResult = capture(this._this__u8e3s4__1, this.ledger_1, this_0, this);', "prepTrace('capture_start');\n          suspendResult = capture(this._this__u8e3s4__1, this.ledger_1, this_0, this);"),
 ('var file = capturePayload(this._this__u8e3s4__1, captured);', "prepTrace('capture_encode_start');\n          var file = capturePayload(this._this__u8e3s4__1, captured);\n          prepTrace('capture_encode_done');"),
 ('suspendResult = this._this__u8e3s4__1.store_1.checkpoint_b8gnld_k$(this);', "prepTrace('capture_checkpoint_start');\n          suspendResult = this._this__u8e3s4__1.store_1.checkpoint_b8gnld_k$(this);"),
 ('this.batch1__1 = this.next2__1;', "prepTrace('capture_checkpoint_done');\n          this.batch1__1 = this.next2__1;"),
])
rewrite('prepared',[
 ('var tmp_0 = this;', "prepTrace('presentation_start');\n          var tmp_0 = this;"),
 ('var file = suspendResult;', "prepTrace('presentation_stored_file_ready');\n          var file = suspendResult;"),
 ('this.preparation1__1.add_cij8lp_k$(toParsedImportFile(file));', """var parsedFile = toParsedImportFile(file);
          prepTrace('presentation_file_normalized');
          this.preparation1__1.add_cij8lp_k$(parsedFile);
          prepTrace('presentation_file_scanned');"""),
])
p.write_text(s)
p=p.with_name("host.mjs")
s=p.read_text().replace("""    const { rss, heapUsed, external, arrayBuffers } = process.memoryUsage();
    const io""","""    const { rss, heapUsed, heapTotal, external, arrayBuffers } = process.memoryUsage();
    const hwm = process.platform === 'linux'
        ? Number(/^VmHWM:\\s+(\\d+)/m.exec(readFileSync('/proc/self/status','utf8'))?.[1] ?? NaN) * 1024 : null;
    const io""",1).replace('phase, timeMs, rss, heapUsed, external, arrayBuffers, count, physicalReadBytes','phase, timeMs, rss, hwm, heapUsed, heapTotal, external, arrayBuffers, count, physicalReadBytes',1)
p.write_text(s)
