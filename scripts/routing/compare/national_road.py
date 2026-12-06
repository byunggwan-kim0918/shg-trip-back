"""Offline KR/JP coverage audit. One sequential non-root CLI in the pinned deployment image."""
import json
import subprocess
import sys
from pathlib import Path

# Urban probes around administrative centres. These are coverage samples, not surveyed entrances.
KR = """Seoul 37.5663 126.9779
Busan 35.1796 129.0756
Daegu 35.8714 128.6014
Incheon 37.4562 126.7052
Gwangju 35.1595 126.8526
Daejeon 36.3504 127.3845
Ulsan 35.5384 129.3114
Suwon 37.2636 127.0286
Chuncheon 37.8813 127.7300
Cheongju 36.6424 127.4890
Hongseong 36.6012 126.6608
Jeonju 35.8242 127.1480
Mokpo 34.8118 126.3922
Andong 36.5684 128.7294
Changwon 35.2280 128.6811
Jeju 33.4996 126.5312
Sejong 36.4801 127.2890"""
JP = """Sapporo 43.0619 141.3544
Aomori 40.8222 140.7474
Morioka 39.7036 141.1527
Sendai 38.2682 140.8694
Akita 39.7199 140.1035
Yamagata 38.2554 140.3396
Fukushima 37.7608 140.4747
Mito 36.3659 140.4712
Utsunomiya 36.5551 139.8828
Maebashi 36.3895 139.0634
Saitama 35.8617 139.6455
Chiba 35.6073 140.1063
Tokyo 35.6896 139.7006
Yokohama 35.4447 139.6425
Niigata 37.9161 139.0364
Toyama 36.6953 137.2113
Kanazawa 36.5611 136.6562
Fukui 36.0641 136.2196
Kofu 35.6622 138.5684
Nagano 36.6486 138.1948
Gifu 35.4233 136.7607
Shizuoka 34.9756 138.3831
Nagoya 35.1815 136.9066
Tsu 34.7186 136.5057
Otsu 35.0179 135.8546
Kyoto 35.0116 135.7681
Osaka 34.6937 135.5023
Kobe 34.6901 135.1955
Nara 34.6851 135.8050
Wakayama 34.2305 135.1708
Tottori 35.5011 134.2351
Matsue 35.4681 133.0484
Okayama 34.6551 133.9195
Hiroshima 34.3853 132.4553
Yamaguchi 34.1785 131.4737
Tokushima 34.0703 134.5548
Takamatsu 34.3428 134.0466
Matsuyama 33.8392 132.7657
Kochi 33.5597 133.5311
Fukuoka 33.5902 130.4017
Saga 33.2635 130.3009
Nagasaki 32.7503 129.8777
Kumamoto 32.8031 130.7079
Oita 33.2396 131.6093
Miyazaki 31.9077 131.4202
Kagoshima 31.5966 130.5571
Naha 26.2124 127.6809"""

def inside(ring, point):
    y, x = point
    return sum((a > y) != (c > y) and x < (d-b)*(y-a)/(c-a)+b
               for (a,b),(c,d) in zip(ring,ring[1:]+ring[:1])) % 2

def cases():
    pts = {'Gangneung': (37.7519, 128.8761)}
    for cc, rows in [('KR',KR),('JP',JP)]:
        for row in rows.splitlines():
            name,y,x = row.split()
            a = pts[name] = (float(y),float(x))
            for mode in ['auto','pedestrian']:
                yield cc,name,mode,a,(round(a[0]+.005,5),round(a[1]+.007,5))
    for cc, start, end in [('KR','Incheon','Busan'),('KR','Gwangju','Gangneung'),
                           ('JP','Tokyo','Osaka'),('JP','Fukuoka','Sendai')]:
        yield cc,start+'-'+end,'auto',pts[start],pts[end]
    for cc,name,a,b in [('KR','Jeju-Seogwipo',pts['Jeju'],(33.2541,126.5601)),
                        ('KR','Ulleung',(37.4848,130.9056),(37.494,130.91)),
                        ('JP','Ishigaki',(24.3375,124.1572),(24.344,124.166)),
                        ('JP','Naha-Shuri',pts['Naha'],(26.217,127.718))]:
        for mode in ['pedestrian','auto']:
            yield cc,name,mode,a,b
    for cc,n in [('KR','Busan'),('JP','Osaka')]:
        for m in ['taxi','bicycle']:
            y,x=pts[n]
            yield cc,n,m,pts[n],(y+.005,x+.007)
    for cc,start,end in [('KR','Mokpo','Jeju'),('JP','Aomori','Sapporo'),('KR-JP','Busan','Fukuoka')]:
        yield cc,start+'-'+end,'auto',pts[start],pts[end]

def main(image, assets, config, dest):
    out=Path(dest).resolve()
    out.mkdir(exist_ok=True,parents=True)
    root=Path(json.loads(Path(config).read_text())['mjolnir']['tile_extract']).parent
    areas=json.loads(Path('src/main/resources/routing/admin-areas.json').read_text())
    jobs=list(cases())
    for i,(cc,name,mode,a,b) in enumerate(jobs):
        body=dict(locations=[dict(lat=y,lon=x) for y,x in (a,b)],costing=mode,units='kilometers',
                  date_time=dict(type=1,value='2026-12-09T09:00'),directions_type='maneuvers')
        (out/f'{i}.json').write_text(json.dumps(body))
    script = '''set -eu
test "$(id -u)" = 999
test "$(valhalla_service --version)" = 3.9.3
for i in $(seq 0 "$1"); do
 t=$(date +%s%3N); rc=0
 timeout 4 nice -n 15 prlimit --core=0 --cpu=4 --data=536870912 -- valhalla_service /road.json route /jobs/$i.json >/tmp/result 2>/tmp/err || rc=$?
 echo "$i $rc $(($(date +%s%3N)-t))"
 base64 -w0 /tmp/result; echo
done
cat /sys/fs/cgroup/memory.peak 2>/dev/null || cat /sys/fs/cgroup/memory/memory.max_usage_in_bytes'''
    import base64
    lines=subprocess.check_output(['docker','run','--pull=never','--rm','--network','none','--read-only',
        '--cpus=1','--memory=3g','--memory-swap=3g','--tmpfs','/tmp:size=32m,mode=1777',
        '-v',f'{Path(assets).resolve()}:{root}:ro','-v',f'{Path(config).resolve()}:/road.json:ro',
        '-v',f'{out}:/jobs:ro','--entrypoint','sh',image,'-c',script,'sh',str(len(jobs)-1)],text=True).splitlines()
    results=[]
    for i,(cc,name,mode,a,b) in enumerate(jobs):
        idx,rc,ms=map(int,lines[2*i].split())
        assert idx==i
        raw=base64.b64decode(lines[2*i+1])
        trip=json.loads(raw or '{}').get('trip',{})
        summary=trip.get('summary',{})
        ferry=summary.get('has_ferry') or any(m['type'] in (28,29) for l in trip.get('legs',[]) for m in l['maneuvers'])
        covered=all(any(inside(r,p) for k,v in areas.items() if k.startswith(cc+'-') for r in v) for p in (a,b))
        state='OUTSIDE' if not covered else 'FAIL' if rc or not summary else 'FERRY_REVIEW' if ferry else 'ROUTE'
        results.append(dict(country=cc,name=name,mode=mode,ms=ms,rc=rc,state=state,summary=summary))
    (out/'results.json').write_text(json.dumps(dict(peak=int(lines[-1]),results=results),indent=2))
    for country in ('KR','JP','KR-JP'):
        rows=[r for r in results if r['country']==country]
        print(country,len(rows),[(r['name'],r['mode'],r['state'],r['rc']) for r in rows if r['state']!='ROUTE'])
    print('peak',lines[-1],'max ms',max(r['ms'] for r in results))

if __name__=='__main__':
    main(*sys.argv[1:])
