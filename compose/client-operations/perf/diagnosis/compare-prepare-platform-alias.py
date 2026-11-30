from pathlib import Path
from hashlib import sha256
from copy import deepcopy
import json,sys
p=Path(sys.argv[1])
def normalized(view):
    value=deepcopy(view)
    del value['batch_id']
    for f in value['files']:
        del f['ref']
    for group in value['source_accounts']:
        if group.get('session_group_ref') is not None:
            group['session_group_ref']=group['source_account_ref']
    return value
arms={}
for arm in sys.argv[2:]:
    dest=p/arm
    with (dest/'large-details.json').open() as f:
        raw=json.load(f)
    prepare=next(m for m in raw['measurements'] if m['id']=='large.prepare')
    with (dest/'preparation-audit.json').open() as f:
        audit=json.load(f)
    semantic={'views':[normalized(view) for view in audit['views']], 'captures':audit['captures']}
    if arm=='a1':
        baseline=semantic
    else:
        assert semantic==baseline,arm
    if (dest/'preparation-faults.json').exists():
        with (dest/'preparation-faults.json').open() as f: faults={k:normalized(v) for k,v in json.load(f).items()}
        if arm=='a1':
            baseFaults=faults
        else:
            assert faults==baseFaults,arm
    arms[arm]={
        'resources':prepare,
        'budget':{'maxMs':15000,'maxRssBytes':268435456,'timePassed':prepare['ms']<=15000,'rssPassed':prepare['rssBytes']<=268435456},
        'packageSha256':raw['packageSha256'],
        'viewAndCaptureSha256':sha256(json.dumps(semantic,sort_keys=True).encode()).hexdigest(),
        'preparationFaultsSha256':sha256(json.dumps(faults,sort_keys=True).encode()).hexdigest() if arm in ('a1','b1') else None,
        'sourceMeasureSha256':sha256((dest/'large-details.json').read_bytes()).hexdigest(),
    }
    print(arm,prepare['ms'],prepare['rssBytes'],[(round(x['ms'],3), x['rssBytes']) for x in prepare['checks']['subprocesses']],arms[arm]['viewAndCaptureSha256'])
(p/'summary.json').write_text(json.dumps(arms,indent=2)+'\n')
print(sha256((p/'summary.json').read_bytes()).hexdigest())
