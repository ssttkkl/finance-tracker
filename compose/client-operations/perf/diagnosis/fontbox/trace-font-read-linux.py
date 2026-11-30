import hashlib
import json
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import tempfile

base,candidate,fixtures,job_temp,out,driver=map(Path,sys.argv[1:])
jfr = shutil.which('jfr')
java = shutil.which('java')
assert jfr and java
jfc=job_temp/'font-io-trace.jfc'
subprocess.run([jfr,'configure','--output',str(jfc),'jdk.FileRead#enabled=true','jdk.FileRead#threshold=0ns',
 'jdk.FileRead#stackTrace=true','jdk.ObjectAllocationSample#enabled=true','jdk.ObjectAllocationSample#stackTrace=true',
 'jdk.ObjectAllocationOutsideTLAB#enabled=true','jdk.ObjectAllocationOutsideTLAB#stackTrace=true'],check=True)

flags = [
 '-Xmx256m','-XX:MaxMetaspaceSize=128m','-XX:MaxDirectMemorySize=32m','-Xss512k',
 '-XX:ActiveProcessorCount=1','-XX:+ExitOnOutOfMemoryError','-XX:-HeapDumpOnOutOfMemoryError',
 '-XX:-CreateCoredumpOnCrash','-XX:ErrorFile=/dev/null','-Djava.awt.headless=true',
]
recordings=[]
signatures={}
for tag,install in [('a',base),('b',candidate)]:
    launcher=(install/'bin'/'backend').read_text()
    classpath=re.search(r'^CLASSPATH=(.+)$',launcher,re.M)[1].replace('$APP_HOME',str(install))
    for real in ('open-2.pdf','secure-1.pdf'):
        header={'operation':'icbc'}
        if real.startswith('secure'):
            header['password']='synthetic-fixture-only-613'
        header=json.dumps(header,separators=(',',':')).encode()
        content=(fixtures/real).read_bytes()
        frame=struct.pack('>I',len(header))+header+struct.pack('>I',len(content))+content
        name=f'{tag}-{real}'
        record=out/(name+'.jfr')
        recordings.append(str(record))
        with tempfile.TemporaryDirectory(prefix='ft-pdf-worker-') as home:
            command=[java,*flags,f'-Duser.home={home}',f'-Djava.io.tmpdir={home}',
                      f'-Xlog:jfr*=info:file={job_temp/name}.log',
                      f'-XX:StartFlightRecording=filename={record},settings={jfc},dumponexit=true',
                      '-cp',classpath,'com.finance.tracker.backend.PdfWorker']
            r=subprocess.run(command,input=frame,capture_output=True,cwd=home,env={},timeout=60)
        assert not r.returncode,(name,r.stderr.decode())
        start=r.stdout.index(b'{"document":')
        length=struct.unpack('>I',r.stdout[start-4:start])[0]
        response=r.stdout[start:]
        assert len(response)==length and set(json.loads(response))=={'document'}
        token=hashlib.sha256(response).hexdigest()
        assert signatures.setdefault(real,token)==token
        print(name,length,token,flush=True)

with (out/'font-read-summary.txt').open('w') as report:
    subprocess.run([java,str(driver),*recordings],stdout=report,check=True)
