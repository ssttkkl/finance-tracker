from pathlib import Path
import json
import sys

out = Path(sys.argv[1])
wire = []
for arm in ('base1', 'candidate1', 'candidate2', 'base2'):
    r = json.loads((out / arm / 'large-details.json').read_text())
    assert r['checks']['completed']
    confirm = next(m for m in r['measurements'] if m['id'] == 'large.confirm')
    check = confirm['checks']
    assert check['created'] == 12724
    wire.append((check['submittedBytes'], check['submitSha256']))
    group = next(g for g in r['requestReports'] if g['flow']=='confirm')
    req = group['requests']
    post = [e for e in req if e['route']=='submit']
    assert len(post)==1 and post[0]['status']==202
    assert post[0]['requestWireBytes']==post[0]['requestDecodedBytes']> 60_000_000
    print(arm,r['environment']['java'],r['runnerFacts']['cpuModels'])
    print('confirm',confirm)
    for l in (out/arm/'large-backend.log').read_text().splitlines():
        if l.startswith('frozen_ingress ') or ' cash_import_acceptance ' in l:
            print(l)
    for route in ('submit','status','receiptPage','receiptRows','receiptRelations'):
        xs = [e for e in req if e['route']==route and e['status']!=404]
        if xs:
            print(route, len(xs), [(round(e['serverMs'],3),e['baselineServiceBytes'],e['peakServiceBytes'],e['responseDecodedBytes']) for e in xs[:2]],
                'max',max(e['peakServiceBytes'] for e in xs))
    for g in r['requestReports']:
        if g['flow']=='cold-snapshot':
            pages=[e for e in g['requests'] if e['route']=='snapshotPage']
            assert pages
            print('snapshot samples',[(e['baselineServiceBytes'],e['peakServiceBytes']) for e in pages[:2]])
assert all(item == wire[0] for item in wire), wire
