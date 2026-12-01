import json, pathlib, re, sys, time
source, destination = map(pathlib.Path, sys.argv[1:])
deadline = time.monotonic() + 1000
while time.monotonic() < deadline:
    try:
        initial=json.loads(source.open().readline())
        break
    except (FileNotFoundError, json.JSONDecodeError):
        time.sleep(0.025)
else:
    sys.exit('No review process marker')
pid=initial['pid']
with destination.open('w',buffering=1) as out:
    while True:
        try:
            status=pathlib.Path(f'/proc/{pid}/status').read_text()
        except (FileNotFoundError, ProcessLookupError):
            break
        values={name:int(value)*1024 for name,value in re.findall(r'^(VmRSS|VmHWM|RssAnon|RssFile):\s*(\d+) kB',status,re.M)}
        if 'VmHWM' not in values: break
        out.write(json.dumps({'pid':pid,'epochMs':time.time_ns()/1e6,'monoNs':time.monotonic_ns(),**values})+'\n')
        time.sleep(0.020)
