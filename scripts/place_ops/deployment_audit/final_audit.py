import base64
import hmac
import json
import os
import re
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
import zipfile
from contextlib import contextmanager
from pathlib import Path

import psycopg
import audit_reference
from verification_policy import Budget, BudgetError, require, starting_schema, pinned_schema, search_outcome, storage_progress

BUDGET=None
APP_KEY=os.urandom(32)

def remaining(seconds=15):
    return BUDGET.remaining(seconds) if BUDGET is not None else seconds
GUEST=None

def emit(**fields):
    print(json.dumps(fields,ensure_ascii=False),flush=True)

def check_isolated_database():
    host = os.environ.get("DB_HOST", "")
    if os.environ.get("P6_LOCAL_FIXTURE") == "1":
        require(host in {"localhost", "127.0.0.1", "::1"}, "fixture_database_must_be_loopback")
        return
    clone_id = os.environ.get("P6_ISOLATED_DB_ID", "")
    require(
        re.fullmatch(r"shg-p6-review-[a-z0-9]{8,14}", clone_id) is not None
        and re.fullmatch(re.escape(clone_id) + r"\.[a-z0-9]+\.ap-northeast-2\.rds\.amazonaws\.com", host)
        is not None,
        "isolated_rds_endpoint_required",
    )

def db():
    return psycopg.connect(host=os.environ['DB_HOST'],dbname='trip',user=os.environ['DB_MASTER_USER'],
                           password=os.environ['DB_MASTER_PASSWORD'],sslmode=('disable' if os.environ.get('P6_LOCAL_FIXTURE')=='1' else 'require'),
                           connect_timeout=8,autocommit=True)

FLYWAY_VERSION_SQL = """
    SELECT max(version::int) FILTER(WHERE version ~ '^[0-9]+$' AND success),
           count(*) FILTER(WHERE NOT success)
    FROM flyway_schema_history
"""

def backup_version():
    with db() as conn, conn.transaction():
        conn.execute("SET TRANSACTION READ ONLY")
        conn.execute("SELECT set_config('statement_timeout',%s,true)",(str(int(remaining(8)*1000)),))
        return conn.execute(FLYWAY_VERSION_SQL).fetchone()

def snapshot(label,*,inspect=False):
    with db() as conn, conn.transaction():
        conn.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY")
        conn.execute("SELECT set_config('statement_timeout',%s,true)",(str(max(100,int(remaining(30)*1000))),))
        fly=conn.execute(FLYWAY_VERSION_SQL).fetchone()
        ms=conn.execute("SELECT version,execution_time FROM flyway_schema_history WHERE version ~ '^[0-9]+$' AND version::int>=77 ORDER BY installed_rank").fetchall()
        vp=conn.execute("SELECT convalidated,pg_relation_filenode('places'::regclass) FROM pg_constraint WHERE conrelid='places'::regclass AND conname='chk_places_deactivated_reason'").fetchone()
        value={'flyway':fly,'migration_ms':ms,'v95_constraint_validated':vp[0] if vp else None,'place_heap':vp[1] if vp else None}
        if inspect:
            emit(stage='cold_storage_probe',samples=audit_reference.cold_probe(conn))
        refs, plans, times=audit_reference.refs(conn,inspect=inspect)
        value['refs']=refs
        emit(stage=label,**value,reference_indexes=plans,reference_ms=times)
        return value

def legacy_inventory():
    with db() as conn, conn.transaction():
        conn.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY")
        conn.execute("SELECT set_config('statement_timeout',%s,true)",(str(max(100,int(remaining(30)*1000))),))
        offsets,typ,plan=audit_reference.inventory(conn)
        emit(stage='legacy_inventory',counts=offsets,embedding_type=typ,scan=plan)

def watch_places_locks(stop,out):
    with db() as conn:
        began=time.monotonic()
        waiting=[]; granted=[]
        last_ungranted=granted_before=granted_after=None
        while not stop.is_set():
            rows=conn.execute("""
                SELECT l.granted FROM pg_locks l JOIN pg_stat_activity a ON a.pid=l.pid
                WHERE l.relation='places'::regclass AND l.mode='AccessExclusiveLock'
                  AND a.application_name='phase6-v95'
            """).fetchall()
            current=time.monotonic()
            has_granted=any(x[0] for x in rows)
            if has_granted:
                if not granted: granted_before=last_ungranted
                granted.append(current)
            else:
                if granted and granted_after is None: granted_after=current
                last_ungranted=current
            if any(not x[0] for x in rows): waiting.append(current)
            stop.wait(0.003)
        def delta(items):
            return round((items[-1]-items[0])*1000,2) if len(items)>1 else None
        out.update(wait_seen=bool(waiting),wait_span_ms=delta(waiting),granted_seen=bool(granted),
                   granted_span_ms=delta(granted),granted_upper_ms=round((granted_after-granted_before)*1000,2) if granted_after and granted_before else None,poll_ms=3,
                   first_wait_ms=round((waiting[0]-began)*1000) if waiting else None)
def token(key):
    b64=lambda v:base64.urlsafe_b64encode(v).rstrip(b'=')
    hdr=b64(b'{"alg":"HS256","typ":"JWT"}')
    body=b64(json.dumps({'sub':'9223372036854770000','role':'GUEST','exp':int(time.time())+900}).encode())
    sig=b64(hmac.digest(key,hdr+b'.'+body,'sha256'))
    return b'.'.join([hdr,body,sig]).decode()
@contextmanager
def app_session(name, port, pin=False, flyway=True,expect_block=False,label=None):
    jar='/audit/'+name+'.jar'; start=time.monotonic()
    boot_timeout=remaining(120)
    key=APP_KEY
    label=label or name
    with tempfile.TemporaryDirectory() as tmp:
        p=Path(tmp)
        with zipfile.ZipFile(jar) as z:
            for filename in ['application.yml','application-prod.yml','application-routing.yml']:
                full='BOOT-INF/classes/'+filename
                if full in z.namelist():
                    b = re.sub(r"(?m)^  config:\n    import: aws-secretsmanager:[^\n]+\n", "", z.read(full).decode())
                    require("aws-secretsmanager:" not in b, "live_secret_import_in_application_config")
                    (p/filename).write_text(b)
        env={k:v for k,v in os.environ.items() if k not in {'DB_MASTER_PASSWORD','PILOT_REPORT_PASSWORD'} }
        env.update(DB_USERNAME=os.environ['DB_MASTER_USER'],DB_PASSWORD=os.environ['DB_MASTER_PASSWORD'],
                   REDIS_HOST='127.0.0.1',PLANNING_ENABLED_COUNTRIES='KR,JP,CN,VN,TW',JWT_SECRET=base64.urlsafe_b64encode(key).decode().rstrip('='),
                   WITHDRAWAL_IDENTITY_HMAC_KEY=base64.urlsafe_b64encode(os.urandom(32)).decode().rstrip('='),
                   OPENAI_API_KEY='isolation-disabled', ANTHROPIC_API_KEY='isolation-disabled',
                   **{p+'_'+suffix:'isolation-disabled' for p in ['GOOGLE','KAKAO','NAVER'] for suffix in ['CLIENT_ID','CLIENT_SECRET']})
        common=['java','-Xmx1100m','-XX:ActiveProcessorCount=1','-jar',jar,f'--spring.config.location=file:{tmp}/','--spring.profiles.active=prod',
          '--server.address=127.0.0.1',f'--server.port={port}','--spring.data.redis.ssl.enabled=false',
          '--spring.datasource.hikari.minimum-idle=1','--spring.datasource.hikari.maximum-pool-size=3',
          '--spring.datasource.hikari.connection-init-sql=SET lock_timeout TO '+('2500' if expect_block else '5000'),
          '--spring.cloud.aws.secretsmanager.enabled=false','--place.promote-enrich.enabled=false',
          '--place.catalog.s3-keys='+('catalog/jp.parquet' if not pin else ''),
          '--place.catalog.require-release='+str(pin).lower(),
          '--spring.flyway.enabled='+str(flyway).lower(),
          '--spring.datasource.url=jdbc:postgresql://'+os.environ['DB_HOST']+':5432/trip?sslmode='+('disable' if os.environ.get('P6_LOCAL_FIXTURE')=='1' else 'require')+'&ApplicationName=phase6-'+name,
          '--logging.file.name='+tmp+'/app.log']
        def req(path, method='GET', payload=None, bearer=None, timeout=15):
            body=json.dumps(payload).encode() if payload is not None else None
            r=urllib.request.Request(f'http://127.0.0.1:{port}'+path,data=body,method=method,
                                     headers={'Authorization':'Bearer '+(bearer or token(key)), 'Content-Type':'application/json'})
            try:
                with urllib.request.urlopen(r,timeout=remaining(timeout)) as response:
                    return response.status,json.loads(response.read())
            except urllib.error.HTTPError as exc:
                return exc.code,{}
        with (p/'console').open('wb') as out:
            java=subprocess.Popen(common,env=env,stdout=out,stderr=subprocess.STDOUT)
            lock_result={}
            stop_sampler=threading.Event()
            sampler=None
            if name=='v95' and label in ('v95_lock_conflict','v95_first'):
                sampler=threading.Thread(target=watch_places_locks,args=(stop_sampler,lock_result),daemon=True)
                sampler.start()
            try:
                ok=False
                while java.poll() is None and time.monotonic()-start<boot_timeout:
                    try:
                        code,body=req('/actuator/health',timeout=3)
                        if code==200 and body.get('status')=='UP':
                            ok=True;break
                    except (OSError,ValueError): pass
                    time.sleep(1)
                log=(p/'console').read_text(errors='replace')
                matched=[k for k in ['canceling statement due to lock timeout','55P03','APPLICATION FAILED TO START','Migration checksum mismatch','permission denied','Connection refused','SQL State','NoSuchBeanDefinitionException','missing table','FlywayValidateException','UnsatisfiedDependencyException','PLACE_PILOT_DISABLED'] if k in log]
                consumed='장소 카탈로그 받음' in log or '장소 카탈로그 적용 세대' in log
                stop_sampler.set()
                if sampler: sampler.join(5)
                emit(stage=label,places_lock=lock_result,boot=ok,config='pinned' if pin else 'legacy',seconds=round(time.monotonic()-start,2),catalog_loaded=consumed,failure_markers=matched)
                if expect_block:
                    if ok or not (lock_result.get('wait_seen') and ('55P03' in matched or 'canceling statement due to lock timeout' in matched)):
                        raise RuntimeError('v95_lock_failure_not_reproduced')
                    yield None
                    return
                if not ok or not consumed: raise RuntimeError('app_boot_or_catalog')
                yield req
            finally:
                stop_sampler.set()
                if sampler: sampler.join(3)
                if java.poll() is None:
                    java.terminate()
                    try: java.wait(timeout=8)
                    except subprocess.TimeoutExpired: java.kill(); java.wait()
def search_probe(req, label):
    observations=[]
    confirmed_results=0
    for probe, term in enumerate(['Tokyo','Kyoto','浅草','서울'],1):
        began=time.monotonic()
        limit=remaining(15)
        try:
            code,body=req('/api/places/search?size=5&keyword='+urllib.parse.quote(term),timeout=limit)
        except TimeoutError:
            if limit<15: raise BudgetError('execution_deadline')
            code=None
            seconds=time.monotonic()-began
            outcome=search_outcome(None,seconds,False,timed_out=True)
            observations.append(outcome)
            emit(stage='place_search',app=label,probe=probe,outcome=outcome,
                 service_limit_s=5,diagnostic_limit_s=15,seconds=round(seconds,3))
            continue
        page=(body.get('data') or {}).get('content')
        seconds=time.monotonic()-began
        outcome=search_outcome(code,seconds,isinstance(page,list))
        observations.append(outcome)
        if isinstance(page,list):
            confirmed_results+=len(page)
        emit(stage='place_search',app=label,probe=probe,outcome=outcome,
             http=code,results=len(page) if isinstance(page,list) else None,seconds=round(seconds,3),
             service_limit_s=5,diagnostic_limit_s=15)
    require('functional_failure' not in observations, f'{label}_search_http_or_payload_failure')
    if 'diagnostic_timeout' not in observations:
        require(confirmed_results>0,f'{label}_known_search_empty')
    return confirmed_results>0 and all(x=='within_5s' for x in observations)

def verify_core(req,label,*,save=True):
    with db() as conn,conn.transaction():
        conn.execute("SET TRANSACTION READ ONLY")
        conn.execute("SELECT set_config('statement_timeout',%s,true)",(str(int(remaining(10)*1000)),))
        row=conn.execute("SELECT id FROM places WHERE country='JP' AND active AND merged_into_id IS NULL LIMIT 1").fetchone()
    require(bool(row),f'{label}_existing_place_missing')
    status,response=req('/api/places/'+str(row[0]))
    require(status==200 and bool(response.get('data')), f'{label}_existing_place_detail')
    if save:
        test_itinerary(req,label)
    emit(stage='core_service',app=label,status='pass',indexed_place_and_itinerary=save)

def run_app(*args,**kwargs):
    with app_session(*args,**kwargs):
        pass

def test_itinerary(req,label):
    global GUEST
    if GUEST is None:
        status,data=req('/api/auth/guest',method='POST',payload={})
        if status!=200: raise RuntimeError('synthetic_guest_issue_'+str(status))
        bearer=data['data']['accessToken']
        part=bearer.split('.')[1]
        user=int(json.loads(base64.urlsafe_b64decode(part+'='*((-len(part))%4)))['sub'])
        GUEST=(bearer,user)
    bearer,user=GUEST
    trip=step=None
    try:
        with db() as conn,conn.transaction():
            place=conn.execute("SELECT id FROM places WHERE country='JP' AND active AND merged_into_id IS NULL LIMIT 1").fetchone()[0]
            trip=conn.execute("""INSERT INTO itineraries(user_id,title,destination,start_date,end_date,cover_place_id)
                VALUES (%s,'phase6 isolated validation','Tokyo',current_date+30,current_date+30,%s) RETURNING id""",(user,place)).fetchone()[0]
            step=conn.execute("""INSERT INTO itinerary_steps(itinerary_id,step_order,day_number,start_time,end_time,place_id)
                VALUES (%s,1,1,'10:00','11:00',%s) RETURNING id""",(trip,place)).fetchone()[0]
            conn.execute("INSERT INTO alternative_options(step_id,place_id,option_order) VALUES (%s,%s,1)",(step,place))
        uri=f'/api/itineraries/{trip}'
        read,_=req(uri,bearer=bearer)
        saved,_=req(uri,method='PUT',payload={'title':'phase6 isolated validation saved'},bearer=bearer)
        reread,response=req(uri,bearer=bearer)
        title=(response.get('data') or {}).get('title')
        emit(stage=label,itinerary={'get':read,'put':saved,'reread':reread,'persisted':title=='phase6 isolated validation saved'})
        if (read,saved,reread)!=(200,200,200) or title!='phase6 isolated validation saved':
            raise RuntimeError('synthetic_itinerary_check')
    finally:
        with db() as conn,conn.transaction():
            if step:
                conn.execute("DELETE FROM alternative_options WHERE step_id=%s",(step,))
                conn.execute("DELETE FROM itinerary_steps WHERE id=%s",(step,))
            if trip: conn.execute("DELETE FROM itineraries WHERE id=%s AND user_id=%s",(trip,user))

def check():
    remaining()
    restored_flyway=backup_version()
    starting_schema(restored_flyway)
    expected = os.environ.get("P6_EXPECT_RESTORED_FLYWAY")
    if expected is not None:
        require(restored_flyway == (int(expected), 0), "restored_backup_not_at_expected_flyway")
    emit(stage='backup_and_flyway_checked',raw=restored_flyway)
    with db() as conn, conn.transaction():
        conn.execute("SET TRANSACTION READ ONLY")
        conn.execute("SELECT set_config('statement_timeout',%s,true)",(str(int(remaining(12)*1000)),))
        emit(stage='storage_readiness',
             **storage_progress(json.loads(os.getenv('P6_STORAGE_STATE','{}'))),sample_limit=128,
             indexed_reads=audit_reference.cold_probe(conn))
    restored=snapshot('snapshot_baseline')
    require(restored['flyway']==restored_flyway,'restored_flyway_changed')
    migration_error=None
    rollback_error=None
    old_perf=new_perf=rollback_perf=False
    with app_session('baseline',18080,label='baseline_operating') as old:
        baseline=snapshot('running_app_baseline') if restored['flyway'][0]!=94 else restored
        pinned_schema(baseline,restored,94)
        verify_core(old,'baseline_operating')
        old_perf=search_probe(old,'baseline_operating')
        emit(stage='operating_baseline',status='pass',search_within_5s=old_perf)
        with db() as blocker,blocker.transaction():
            blocker.execute("LOCK TABLE places IN ACCESS SHARE MODE")
            run_app('v95',18081,expect_block=True,label='v95_lock_conflict')
        recovered=snapshot('after_conflict')
        pinned_schema(recovered,baseline,94)
        verify_core(old,'old_after_conflict',save=False)
        try:
            with app_session('v95',18081,label='v95_first') as new:
                mid=snapshot('after_v95')
                pinned_schema(mid,baseline,95,same_heap=True)
                emit(stage='v95_migration',status='pass')
                verify_core(new,'v95_first')
                new_perf=search_probe(new,'v95_first')
                verify_core(old,'old_coexisting_v95')
                require(new('/actuator/health')[0]==200 and old('/actuator/health')[0]==200,
                        'coexisting_app_unhealthy')
                emit(stage='v95_coexisting_apps_pass')
        except Exception as exc:
            migration_error=exc
            emit(stage='v95_candidate_failure',error_type=type(exc).__name__)
    try:
        remaining()
        installed=snapshot('v95_schema_before_rollback')
        require(installed['flyway'][0] in (94,95),'rollback_schema_unknown')
        pinned_schema(installed,baseline,installed['flyway'][0],same_heap=True)
        with app_session('baseline',18080,label='baseline_rollback') as old:
            verify_core(old,'baseline_rollback')
            rollback_perf=search_probe(old,'baseline_rollback')
        rolled=snapshot('after_baseline_rollback')
        pinned_schema(rolled,baseline,installed['flyway'][0],same_heap=True)
        emit(stage='previous_app_rollback',status='pass',search_within_5s=rollback_perf)
    except Exception as exc:
        rollback_error=exc
        emit(stage='previous_app_rollback',status='failed',error_type=type(exc).__name__)
    if migration_error or rollback_error:
        raise (migration_error or rollback_error)
    with app_session('v95',18080,label='v95_restart') as new:
        verify_core(new,'v95_restart')
    emit(stage='v95_independent_pass',candidate_search_within_5s=new_perf,
         baseline_search_within_5s=old_perf,rollback_search_within_5s=rollback_perf)
    if os.getenv('P6_INCLUDE_V96','0')=='0':
        emit(stage='audit_complete',flyway=[95,0],v96_requested=False,
             search_performance_verified=old_perf and new_perf and rollback_perf)
        return
    with app_session('v96',18080) as new:
        verify_core(new,'v96')
    with db() as conn,conn.transaction():
        conn.execute("INSERT INTO place_catalog_releases (country,generation,sha256,object_version) VALUES ('JP',1,%s,%s)",(os.environ['PILOT_CATALOG_SHA'],os.environ['PILOT_CATALOG_VERSION']))
    with app_session('v96',18080,pin=True,label='v96_pinned') as new:
        verify_core(new,'v96_pinned')
    after=snapshot('after_v96')
    pinned_schema(after,baseline,96,same_heap=True)
    legacy_inventory()
    emit(stage='audit_complete',legacy_provider_network='isolated',flyway=[96,0],v96_requested=True,
         search_performance_verified=old_perf and new_perf and rollback_perf)

def main():
    global BUDGET
    check_isolated_database()
    BUDGET=Budget(float(os.getenv('P6_AUDIT_SECONDS','540')))
    try:
        check()
    finally:
        if GUEST:
            with db() as conn, conn.transaction():
                conn.execute("DELETE FROM users WHERE id=%s AND role='GUEST'", (GUEST[1],))

if __name__=='__main__':
    try: main()
    except Exception as exc:
        emit(failed=type(exc).__name__,sql_state=getattr(exc,'sqlstate',None),reason=str(exc) if type(exc) is RuntimeError else None)
        sys.exit(2)
