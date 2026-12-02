"""Apply reviewed place corrections to the two named disposable Phase 5 databases."""
import argparse
import json
import math
import os

import psycopg
from psycopg import sql
from psycopg.rows import dict_row
from psycopg.types.json import Jsonb

DATABASES = {"JP": "trip_p5_quality_jp_20261202", "KR": "trip_p5_quality_kr_20261202"}
IDENTITIES = {
    "JP": {
        15235: ("新世界", "浪速区恵美須東2丁目5-17", "overture:18910acc-fe90-4c6e-8544-0327e250b50d"),
        18498: ("文明堂夢彩都店", "元船町10-1", "overture:30c5bfef-00c8-44b9-ad4b-fc16d4d06a3d"),
        32744: ("清水寺", "京都府京都市東山区清水１丁目２９４", "overture:9451246f-d7f0-4a27-b811-89b7abe2c0a8"),
        33417: ("島そば一番地", "1-1 Ishigaki", "overture:98f29e47-e60b-4f09-9625-077d41f17892"),
        37673: ("Kenroku-en", "1 Kenrokumachi", "overture:b3d3108d-ec90-4793-b038-942d4132c65e"),
        42051: ("金沢都ホテル", "此花町6-10", "overture:cfbf8afb-1923-4e4d-8e50-648e14897e30"),
        48137: ("五稜郭 (Goryokaku)", "五稜郭町44", "overture:f505f11d-455c-4a76-9146-e7c6c6c8a265"),
        49299: ("ハピネス・カフェ", "此花区桜島2丁目1-33", "overture:fbda6349-fb72-4f3e-b7fe-6b271c782cab"),
        53956: ("TUBE Sq", "中部国際空港 第1ターミナル1F", "overture:f6cb5508-1fff-4208-af09-1f3832789898"),
    },
    "KR": {
        4298: ("인천국제공항", "영종구 공항로 272", "fsq:4ca5bb5d965c9c744ca7c7fa"),
        12182: ("Incheon International Airport", "15-1 Namhak-dong", "fsq:69d2533b14de6353640e7317"),
        1809242: ("동대문디자인플라자", "중구 을지로 281", "fsq:4b8220d2f964a52036cb30e3"),
    },
}
MIYAKO = "https://www.miyakohotels.ne.jp/company/history/"
KINTETSU = "https://www.kintetsu-g-hd.co.jp/ir/investor/data/20180522setumeikai_siryou.pdf#page=29"
ISHIGAKI = "https://www.shimasoba-yaeyama.jp/ishigaki"
NAHA = "https://www.shimasoba-yaeyama.jp/naha"
GORYOKAKU = "https://www.city.hakodate.hokkaido.jp/docs/2023122800080/file_contents/koen_renrakusaki_ichiran.pdf"
KENROKU = "https://shiro-niwa.pref.ishikawa.lg.jp/kenrokuen-garden/info.html"
CASTLE = "https://shiro-niwa.pref.ishikawa.lg.jp/kanazawa-castle/info/"
AIRPORT = "https://www.airport.kr/sites/ap_en/index.do"
DDP = "https://culture.seoul.go.kr/en/night/sub/viewSpot/view.do?targetName=mainService&viewId=19"
DDP_NEARBY = (
    "https://m.tripinfo.co.kr/info.html?content_type_id=39&content_id=2642972&navi=trip_rank-all&rd=/rd/m/info/food",
    "https://m.tripinfo.co.kr/info.html?content_type_id=39&content_id=2653657&navi=trip_rank-all&rd=/rd/m/info/food",
    "https://m.tripinfo.co.kr/info.html?content_type_id=39&content_id=2653697&navi=trip_rank-all&rd=/rd/m/info/food",
    "https://m.tripinfo.co.kr/info.html?content_type_id=39&content_id=2679082&navi=trip_rank-all&rd=/rd/m/info/food",
)
DAYS = ("mon", "tue", "wed", "thu", "fri", "sat", "sun")
WEEK_KO = ("월", "화", "수", "목", "금", "토", "일")


def official(conn, pid, field, source, value, evidence, kind="OFFICIAL"):
    return conn.execute("""
        INSERT INTO place_fact_claims(place_id,field,value,source_kind,source_ref,method,evidence)
        VALUES (%s,%s,%s,%s,%s,'dataset',%s)
        ON CONFLICT(place_id,field,source_ref,method) DO UPDATE SET value=excluded.value,
          source_kind=excluded.source_kind,evidence=excluded.evidence,observed_at=now(),superseded_at=NULL
        WHERE (place_fact_claims.value,place_fact_claims.source_kind,place_fact_claims.evidence)
              IS DISTINCT FROM (excluded.value,excluded.source_kind,excluded.evidence)
           OR place_fact_claims.superseded_at IS NOT NULL
        """, (pid, field, Jsonb(value), kind, source, evidence)).rowcount


def withdraw(conn, pid, sources, fields=None, *, keep_verified=False):
    return conn.execute("""
        UPDATE place_fact_claims SET superseded_at=now() WHERE place_id=%s AND source_ref=ANY(%s)
         AND superseded_at IS NULL AND (%s::text[] IS NULL OR field=ANY(%s::text[]))
         AND (NOT %s OR method <> 'dataset')
        """, (pid, list(sources), fields, fields, keep_verified)).rowcount


def reject(conn, pid, sources, reason):
    return conn.execute("""
        UPDATE place_web_sources s SET status='REJECTED',reject_reason=%s
        FROM web_pages w WHERE w.id=s.page_id AND s.place_id=%s AND w.url=ANY(%s)
         AND (s.status,s.reject_reason) IS DISTINCT FROM ('REJECTED', %s)
        """, (reason, pid, list(sources), reason)).rowcount


def set_place(conn, pid, values):
    columns = [sql.Identifier(name) for name in values]
    assignments = sql.SQL(", ").join(sql.SQL("{}=%s").format(col) for col in columns)
    differences = sql.SQL(" OR ").join(sql.SQL("{} IS DISTINCT FROM %s").format(col) for col in columns)
    return conn.execute(sql.SQL("UPDATE places SET {} WHERE id=%s AND ({})").format(assignments, differences),
                        (*values.values(), pid, *values.values())).rowcount


def deactivate(conn, pid):
    return conn.execute("""
        UPDATE places SET active=false,deactivated_reason='policy',deactivated_at=coalesce(deactivated_at,now())
        WHERE id=%s AND (active OR deactivated_reason IS DISTINCT FROM 'policy' OR deactivated_at IS NULL)
        """, (pid,)).rowcount


def weekly_text(schedule):
    def time(minutes):
        return f"{minutes // 60:02d}:{minutes % 60:02d}"
    return ", ".join(f"{letter}요일: " + " / ".join(f"{time(a)} ~ {time(b)}" for a, b in schedule[day])
                     for day,letter in zip(DAYS,WEEK_KO))


def verify_identity(conn, country):
    for pid,(name,address,ref) in IDENTITIES[country].items():
        provider, record = ref.split(":",1)
        row = conn.execute("""
            SELECT p.name,p.address,p.merged_into_id,
                EXISTS(SELECT 1 FROM place_source_refs WHERE place_id=p.id AND source=%s AND source_record_id=%s)
                OR (%s='fsq' AND fsq_place_id=%s) AS owns_ref
            FROM places p WHERE p.id=%s AND p.country=%s
            """, (provider,record,provider,record,pid,country)).fetchone()
        if not row or (row["name"],row["address"],row["merged_into_id"],row["owns_ref"]) != (name,address,None,True):
            raise ValueError(f"Unexpected place identity for {country} {pid}")


def japan(conn):
    changes = {}
    changes[42051] = deactivate(conn,42051) + official(conn,42051,"listing_status",MIYAKO,
        {"status":"permanently_closed","year":2017,"scope":"hotel"},
        "운영사 연혁 영업 종료. 모회사 결산으로 대조: " + KINTETSU)
    changes[15235] = withdraw(conn,15235,[
        "https://osaka-info.jp/information/ticket/travel-passes/",
        "https://www.knt.co.jp/meito/sp/shinsekai/chugokushikoku.html"], ["admission_fee"])
    changes[15235] += set_place(conn,15235,dict(admission_fee=None,admission_fee_local=None,admission_currency=None,
                                               admission_fee_source=None))
    changes[32744] = withdraw(conn,32744,["https://www.kiyomizudera.or.jp/access.php",
                                           "https://www.kiyomizudera.or.jp/event/"],["last_entry"])

    changes[33417] = withdraw(conn,33417,[NAHA]) + reject(conn,33417,[NAHA],"review:wrong_branch")
    changes[33417] += withdraw(conn,33417,[ISHIGAKI],["last_entry"])
    schedule = {day: [[630,930]] if day == "thu" else [[630,930],[1080,1290]] for day in DAYS}
    changes[33417] += set_place(conn,33417,dict(opening_hours=weekly_text(schedule),opening_hours_source="site"))
    changes[33417] += withdraw(conn,33417,[ISHIGAKI],["opening_hours"],keep_verified=True)
    changes[33417] += official(conn,33417,"opening_hours",ISHIGAKI,{"days":schedule},
                              "이시가키 본점의 점심·저녁 영업. 목요일에는 점심만 운영.")
    changes[33417] += official(conn,33417,"last_order",ISHIGAKI,{"lunch":900,"dinner":1260,"dinner_except":["thu"]},
                              "본점의 점심·저녁 주문 마감은 별도다.")

    other_site = [CASTLE+"exhibition.php", CASTLE+"fee.php", CASTLE+"open.php"]
    changes[37673] = withdraw(conn,37673,other_site) + reject(conn,37673,other_site,"review:wrong_facility")
    changes[37673] += withdraw(conn,37673,["https://kenrokuen.or.jp/","https://kenrokuen.or.jp/photo-guide/",
        "https://kenrokuen.or.jp/information/","https://shiro-niwa.pref.ishikawa.lg.jp/kenrokuen-garden/access.html",KENROKU],
        ["opening_hours","closed_days","last_entry"],keep_verified=True)
    changes[37673] += set_place(conn,37673,dict(opening_hours=None,opening_hours_source=None,
        admission_fee=None,admission_fee_local=320,admission_currency="JPY",admission_fee_source="tourism"))
    changes[37673] += official(conn,37673,"seasonal_hours",KENROKU,{"seasonal":True,"windows":[
        {"months":[3,4,5,6,7,8,9],"from_mm_dd":"03-01","through_mm_dd":"10-15","scope":"viewing_area","area":"garden","opens":420,"closes":1080,"last_entry":1050},
        {"months":[11,12,1,2],"from_mm_dd":"10-16","through_mm_dd":"02-end","scope":"viewing_area","area":"garden","opens":480,"closes":1020,"last_entry":990}]},
        "정원 일반 개방. 10월 중순 전환, 조기 무료 입장과 별도 행사 시간은 분리.")
    changes[37673] += official(conn,37673,"closed_days",KENROKU,{"days":[],"none":True,"scope":"garden"},
        "정원은 연중무휴. 정원 내 시설의 휴무는 별도.", "TOURISM")

    changes[48137] = withdraw(conn,48137,["https://www.hakobura.jp/spots/555", "osm:way/180806137"],["opening_hours"])
    changes[48137] += set_place(conn,48137,dict(opening_hours=None,opening_hours_source=None))
    changes[48137] += official(conn,48137,"seasonal_hours",GORYOKAKU,{"seasonal":True,"windows":[
        {"months":[4,5,6,7,8,9,10],"scope":"viewing_area","area":"inside_moat","opens":300,"closes":1140},
        {"months":[11,12,1,2,3],"scope":"viewing_area","area":"inside_moat","opens":300,"closes":1080}]},
        "하코다테시 공원 개방 시간의 해자 안쪽. 별도 건물·타워 제외.")

    meal = conn.execute("""
        SELECT EXISTS(SELECT 1 FROM place_fact_claims WHERE place_id=49299
          AND field='meal_service' AND superseded_at IS NULL
          AND value->'regular_meal'='true'::jsonb
          AND source_ref='https://www.usj.co.jp/web/ja/jp/restaurants/happiness-cafe') AS confirmed
        """).fetchone()["confirmed"]
    if not meal:
        raise ValueError("Happiness Cafe meal-service evidence is missing")
    changes[49299] = set_place(conn,49299,{"place_role":"MEAL"})
    changes[18498] = official(conn,18498,"facility_hours","https://bunmeido.ne.jp/shops/",
        {"scope":"branch","opens":570,"closes":1200,"timezone":"Asia/Tokyo","visit_date_exceptions_verified":False},
        "무사이토점 모토후나마치 10-1 B1F 운영 안내.")
    changes[53956] = official(conn,53956,"check_in","https://hotel-r9.jp/hotels/tubesq/",
        {"all_day":True,"scope":"airport_terminal_capsule","timezone":"Asia/Tokyo","availability_confirmed":False},
        "제1터미널 1층 공식 안내의 24시간 체크인. 객실 재고는 별도.")
    return changes


def korea(conn):
    points = conn.execute("SELECT id,latitude,longitude FROM places WHERE id IN (4298,12182) ORDER BY id").fetchall()
    first, second = ((math.radians(float(row["latitude"])),math.radians(float(row["longitude"]))) for row in points)
    a = math.sin((first[0]-second[0])/2)**2 + math.cos(first[0])*math.cos(second[0])*math.sin((first[1]-second[1])/2)**2
    km = round(12742*math.asin(math.sqrt(a)),1)
    if km < 30:
        raise ValueError("Geographic evidence no longer matches reported airport discrepancy")
    changes = {12182: deactivate(conn,12182) + official(conn,12182,"venue_identity",AIRPORT,
        {"status":"coordinate_conflict","distance_km":km,"verified_terminal_place_id":4298},
        "공식 T1 인천시 공항로 272와 서울 도심 좌표가 다르다. 기존 후보의 실제 주체는 미확인.")}
    changes[1809242] = withdraw(conn,1809242,DDP_NEARBY) + reject(conn,1809242,DDP_NEARBY,"review:wrong_venue")
    schedule = {day:[[600,1200]] for day in DAYS}
    changes[1809242] += set_place(conn,1809242,dict(opening_hours=weekly_text(schedule),opening_hours_source="tourism"))
    changes[1809242] += official(conn,1809242,"opening_hours",DDP,{"days":schedule,"scope":"general_visitor_hours",
        "facility_hours_vary":True},"서울시 DDP 방문 기본 운영시간. 전시·장소별 상세 시간은 별도.","TOURISM")
    return changes


def state(conn, country):
    ids = list(IDENTITIES[country])
    rows = conn.execute("""
        SELECT p.id,p.name,p.address,p.active,p.deactivated_reason,p.deactivated_at,p.place_role,
            p.opening_hours,p.opening_hours_source,p.admission_fee,p.admission_fee_local,p.admission_currency,p.admission_fee_source,
            md5(coalesce(p.embedding::text,'')) AS vector_md5,p.merged_into_id,
            (SELECT coalesce(jsonb_agg(r.source||':'||r.source_record_id ORDER BY r.source,r.source_record_id),'[]')
              FROM place_source_refs r WHERE p.id=r.place_id) AS refs,
            (SELECT count(*) FROM itinerary_steps s WHERE s.place_id=p.id) AS itinerary_refs
        FROM places p WHERE p.id=ANY(%s) ORDER BY p.id
        """, (ids,)).fetchall()
    details = conn.execute("""
        SELECT place_id,id,field,source_ref,value,superseded_at FROM place_fact_claims
        WHERE place_id=ANY(%s) ORDER BY place_id,id
        """, (ids,)).fetchall()
    links = conn.execute("""
        SELECT s.place_id,s.page_id,w.url,s.status,s.reject_reason FROM place_web_sources s
        JOIN web_pages w ON w.id=s.page_id WHERE s.place_id=ANY(%s) ORDER BY s.place_id,s.page_id
        """,(ids,)).fetchall()
    integrity = conn.execute("""
        SELECT (SELECT count(*) FROM places) AS places,
            (SELECT count(*) FROM place_source_refs) AS source_refs,
            (SELECT count(*) FROM place_images) AS images,
            (SELECT md5(string_agg(id::text||':'||coalesce(place_id::text,''),',' ORDER BY id))
             FROM itinerary_steps) AS itinerary_ref_md5,
            (SELECT max(version::int) FROM flyway_schema_history WHERE success AND version~'^[0-9]+$') AS flyway
        """).fetchone()
    return {"places":rows,"claims":details,"links":links,"integrity":integrity}


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--country",choices=tuple(DATABASES),required=True)
    parser.add_argument("--apply",action="store_true")
    args=parser.parse_args()
    db=DATABASES[args.country]
    with psycopg.connect(host="127.0.0.1",dbname=db,user="weShg",password=os.environ["DB_PASSWORD"],
                         options="-c max_parallel_workers_per_gather=0 -c statement_timeout=15000",
                         row_factory=dict_row) as conn:
        conn.read_only=not args.apply
        assert conn.execute("SELECT current_database() AS name").fetchone()["name"]==db
        verify_identity(conn,args.country)
        before=state(conn,args.country)
        if not args.apply:
            print(json.dumps({"db":db,"mode":"report","state":before},ensure_ascii=False,indent=2,default=str))
            return
        adjust=japan if args.country=="JP" else korea
        with conn.transaction(force_rollback=True):
            adjust(conn)
        if state(conn,args.country)!=before:
            raise ValueError("Dry transaction did not restore original state")
        changed=adjust(conn)
        after=state(conn,args.country)
        if before["integrity"]!=after["integrity"]:
            raise ValueError("The correction changed references, counts, or schema")
        guarded=("id","name","address","merged_into_id","refs","vector_md5","itinerary_refs")
        for a,b in zip(before["places"],after["places"]):
            if any(a[key]!=b[key] for key in guarded):
                raise ValueError(f"Changed retained place data for {a['id']}")
        if any(adjust(conn).values()) or state(conn,args.country)!=after:
            raise ValueError("Replaying the correction changed state")
        excluded=[42051] if args.country=="JP" else [12182]
        possible=conn.execute("SELECT id FROM places WHERE id=ANY(%s) AND active", (excluded,)).fetchall()
        if possible:
            raise ValueError("A withdrawn place remains eligible")
        print(json.dumps({"db":db,"mode":"apply","before":before,"after":after,
                          "writes_by_place":changed,"excluded":excluded,"rerun_writes":0,"rollback_verified":True},
                         ensure_ascii=False,indent=2,default=str))


if __name__=="__main__":
    main()
