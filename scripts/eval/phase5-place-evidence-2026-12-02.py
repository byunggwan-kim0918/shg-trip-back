"""Replay source-verified JP place facts only in the named Phase 5 verification snapshot."""
import json
import os
import sys

import psycopg
from psycopg import sql
from psycopg.types.json import Jsonb

SNAPSHOT = "trip_p5_tourapi_jp_20261202"
KYO = "https://www.kiyomizudera.or.jp/news/open-hour.php"
KAN = "https://www.kanazawa21.jp/data_list.php?g=145"
SHIKI = "https://shikisainooka.jp/winter/"
TOMITA = "https://www.farm-tomita.co.jp/en/winter/"
LOMBARD = "https://www.usj.co.jp/web/ja/jp/restaurants/lombards-landing"
HAPPINESS = "https://www.usj.co.jp/web/ja/jp/restaurants/happiness-cafe"
CITYWALK = "https://hardrockjapan.com/location/ucw/"
CENTRAIR = "https://www.centrair.jp/service/hotel.html"
SHELTER = "https://www.env.go.jp/park/yakushima/ywhcc/tozan/huts.html"
NAMES = {
    3053: "Lombard’s Landing", 49299: "ハピネス・カフェ",
    9312: "ハードロックカフェ・ユニバーサル・シティーウォーク大阪", 44602: "ユニバーサル・スタジオ・ジャパン / Universal Studios Japan (USJ)",
    10674: "セルフうどんにじいろ", 39718: "うのまち珈琲店",
    14059: "Sanco Inn Hotel Nagoya Station", 15235: "新世界", 16268: "金沢21世紀美術館",
    20157: "Taro's Parlor", 21588: "B-speak", 32744: "清水寺", 36962: "高塚小屋",
    47066: "Kakiya",
    40932: "Shikisai-No-Oka", 41770: "Farm Tomita", 49998: "Chubu Centrair International Airport",
    53940: "白ひげの滝", 53942: "Hidatakayama Sanmachi", 53946: "Blue Pond", 53950: "Otaru Music Box Museum",
}
CANDIDATES = [
    ("overture:a2eab782-fee3-46c3-8027-1aa66f2db18d", "セントレアホテル", "센트레아 호텔", 34.858578, 136.815903, "Tokoname", "LODGING", "Hotel", "常滑市セントレア1-1", CENTRAIR),
    ("overture:33ed3e62-73ac-45f6-9e1d-d04f10bd8754", "コンフォートホテル中部国際空港", "컴포트 호텔 주부 국제공항", 34.860741, 136.818390, "Tokoname", "LODGING", "Hotel", "常滑市セントレア4-2-3", CENTRAIR),
    ("overture:f6cb5508-1fff-4208-af09-1f3832789898", "TUBE Sq", "튜브 스퀘어", 34.859646, 136.815125, "Tokoname", "LODGING", "Capsule Hotel", "中部国際空港 第1ターミナル1F", CENTRAIR),
    ("fsq:5bdb92d03abcaf002c8bdc6e", "Four Points by Sheraton Nagoya, Chubu International Airport", "포 포인츠 바이 쉐라톤 나고야 주부 국제공항", 34.861660, 136.819107, "Tokoname", "LODGING", "Hotel", "常滑市セントレア4丁目", CENTRAIR),
    ("overture:e252fb73-e80b-442f-bef9-a76a07aed162", "ひがし茶屋街", "히가시차야가이", 36.572559, 136.666672, "Kanazawa", "SIGHT", "Historic District", "金沢市東山", "https://visitkanazawa.jp/en/spot/detail_10212.html"),
    ("overture:7ae83650-616d-421a-8e32-3817d06b57bc", "草間彌生 黄色い南瓜", "쿠사마 야요이 노란 호박", 34.446587, 133.995651, "Naoshima", "SIGHT", "Outdoor Sculpture", "ベネッセハウス 屋外作品", "https://benesse-artsite.jp/special2022/pumpkin.html"),
    ("fsq:4baec72ef964a5203dd73be3", "北一硝子 三号館", "기타이치 글라스 3호관", 43.192478, 141.007145, "Otaru", "SHOPPING", "Glass Shop", "小樽市堺町7-26", "https://kitaichiglass.co.jp/shoplist/"),
    ("overture:9fe709b1-fddb-475c-a813-b72bcf6358c1", "徳川園", "도쿠가와엔", 35.183594, 136.931961, "Nagoya", "SIGHT", "Garden", "名古屋市東区徳川町1001", "https://www.tokugawaen.aichi.jp/guide/index.html"),
    ("fsq:4e26b45d628436bf4d6986a7", "小樽天狗山ロープウェイ 山麓駅", "오타루 덴구야마 로프웨이 산록역", 43.177730, 140.974978, "Otaru", "ACTIVITY", "Sightseeing Cable Car", "小樽市最上2丁目16-15", "https://otaru.gr.jp/shop/tenguyamaropeway"),
]
SAME_SOURCE_REFS = {
    "overture:33ed3e62-73ac-45f6-9e1d-d04f10bd8754": ("overture:3820308a-fd42-4a9a-99a9-5378f6ecced8",),
    "overture:7ae83650-616d-421a-8e32-3817d06b57bc": ("overture:6a0cd6a7-41d5-4d3c-bf1c-1b18061961d2",),
}
DAYS = ("mon", "tue", "wed", "thu", "fri", "sat", "sun")
KO = ("월요일", "화요일", "수요일", "목요일", "금요일", "토요일", "일요일")
INSERT_CLAIM = """
    INSERT INTO place_fact_claims (place_id,field,value,source_kind,source_ref,method,evidence)
    VALUES (%s,%s,%s,%s,%s,'dataset',%s)
    ON CONFLICT (place_id,field,source_ref,method) DO UPDATE SET
       value=excluded.value, evidence=excluded.evidence, observed_at=now(), superseded_at=NULL
    WHERE place_fact_claims.value IS DISTINCT FROM excluded.value
       OR place_fact_claims.evidence IS DISTINCT FROM excluded.evidence OR place_fact_claims.superseded_at IS NOT NULL
"""


def claim(conn, pid, field, value, source, evidence, kind="OFFICIAL"):
    return conn.execute(INSERT_CLAIM, (pid, field, Jsonb(value), kind, source, evidence)).rowcount


def update(conn, pid, **values):
    sets = sql.SQL(",").join(sql.SQL("{}=%s").format(sql.Identifier(key)) for key in values)
    distinct = sql.SQL(" OR ").join(sql.SQL("{} IS DISTINCT FROM %s").format(sql.Identifier(key)) for key in values)
    return conn.execute(sql.SQL("UPDATE places SET {} WHERE id=%s AND ({})").format(sets, distinct),
                        [*values.values(), pid, *values.values()]).rowcount


def supersede(conn, pid, fields, predicate, *params):
    return conn.execute(sql.SQL("""UPDATE place_fact_claims SET superseded_at=now()
          WHERE place_id=%s AND field=ANY(%s) AND superseded_at IS NULL AND ({})""").format(sql.SQL(predicate)),
                        (pid, fields, *params)).rowcount


def regular_hours(conn, pid, windows, source, evidence, **scope):
    def clock(minutes):
        return f"{minutes // 60:02d}:{minutes % 60:02d}"
    formatted = ", ".join(f"{day}: {clock(val[0])} ~ {clock(val[1])}" if val else f"{day}: 휴무"
                          for day, val in zip(KO, windows))
    n = update(conn, pid, opening_hours=formatted, opening_hours_source="site")
    return n + claim(conn, pid, "opening_hours",
                     {"days": {d: [v] if v else [] for d, v in zip(DAYS, windows)}, "seasonal": False, **scope},
                     source, evidence)


def add_candidate(conn, row):
    ref, name, korean, lat, lon, region, role, subtype, address, source_page = row
    refs = sorted((ref, *SAME_SOURCE_REFS.get(ref, ())))
    for item in refs:
        conn.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s,0))", ("place-promote:ref:" + item,))
    existing = conn.execute("""
        SELECT DISTINCT place_id FROM place_source_refs WHERE source || ':' || source_record_id=ANY(%s)
        UNION
        SELECT id FROM places WHERE country='JP' AND active AND
            (fsq_place_id=%s OR (abs(latitude-%s)<0.001 AND abs(longitude-%s)<0.001 AND name=%s))
        """, (refs, ref.split(":")[1] if ref.startswith("fsq:") else None, lat, lon, name)).fetchall()
    if len(existing) > 1:
        raise ValueError(f"Multiple active references for {ref}")
    source, record_id = ref.split(":", 1)
    if existing:
        pid = existing[0][0]
        n = 0
    else:
        category = {"Historic District": "Landmarks and Outdoors > Historic and Protected Site",
                    "Outdoor Sculpture": "Arts and Entertainment > Public Art > Outdoor Sculpture",
                    "Glass Shop": "Retail > Arts and Crafts Store",
                    "Garden": "Landmarks and Outdoors > Garden",
                    "Sightseeing Cable Car": "Travel and Transportation > Cable Car"}.get(subtype)
        category = category or "Travel and Transportation > Lodging > " + ("Capsule Hotel" if subtype == "Capsule Hotel" else "Hotel")
        pid = conn.execute("""
            INSERT INTO places(name,name_ko,address,latitude,longitude,category,region,country,source,fsq_place_id,place_role,active)
            VALUES (%s,%s,%s,%s,%s,%s,%s,'JP',%s,%s,%s,true) RETURNING id
            """, (name, korean, address, lat, lon, category, region, source, record_id if source == "fsq" else None, role)).fetchone()[0]
        n = 1
    for item in refs:
        provider, record = item.split(":", 1)
        n += conn.execute("""INSERT INTO place_source_refs(source,source_record_id,place_id) VALUES(%s,%s,%s)
                              ON CONFLICT DO NOTHING""", (provider, record, pid)).rowcount
    n += claim(conn, pid, "venue_identity", {"scope": subtype, "region": region}, source_page, address,
               "OFFICIAL" if role == "LODGING" else "TOURISM")
    if role == "LODGING":
        n += claim(conn, pid, "lodging_type", {"type": "capsule_hotel" if subtype == "Capsule Hotel" else "hotel"},
                   source_page, "공항 공식 숙박 시설 목록")
        n += claim(conn, pid, "gateway_proximity", {"gateway_place_id": 49998, "airport_island": True},
                   source_page, "공항 공식 섬 내 숙박 시설")
    return pid, n


def record_miyajima_oyster_evidence(conn):
    main, other = 47066, 49369
    identity = conn.execute("""
        SELECT p.name,p.address,p.phone,p.active,p.merged_into_id,p.merge_relation
        FROM places p WHERE country='JP' AND id=%s
        """, (other,)).fetchone()
    if identity not in (("牡蠣屋","宮島町539","0829-44-2747",True,None,None),
                        ("牡蠣屋","宮島町539","0829-44-2747",False,main,"SAME")):
        raise ValueError("Unexpected Kakiya duplicate identity")
    page = "https://www.kaki-ya.jp/foof"
    menu = {"items":[{"name":"牡蠣屋定食"},{"name":"焼き牡蠣"},{"name":"かきめし"},{"name":"かきフライ"}],
            "food_tags":["牡蠣"],"regular_meal":True,"price_verified":False}
    changes = claim(conn,main,"menu",menu,page,"본점 공식 굴 정식·메뉴")
    changes += claim(conn,main,"venue_identity",{"same_place_as":other,"address":"廿日市市宮島町539"},
                     "https://www.miyajima.or.jp/member/food.html","본점 주소와 공개 전화 일치","TOURISM")
    changes += claim(conn,main,"schedule_verification",{"state":"UNKNOWN","scope":"off_season_hours"},
                     "https://www.miyajima.or.jp/member/food.html","계절과 방문일 영업시간 확정 보류","TOURISM")
    merged = update(conn,other,active=False,merged_into_id=main,merge_relation="SAME")
    merged += conn.execute("""UPDATE place_source_refs SET place_id=%s
        WHERE place_id=%s AND source='overture' AND source_record_id='fc3b8dbc-9d0f-475d-a4ae-8aefa74b4b29'
        """, (main,other)).rowcount
    return changes, merged


def apply(conn):
    changed = {}
    def add(pid, count):
        changed[pid] = changed.get(pid, 0) + count

    for pid, name in NAMES.items():
        row = conn.execute("SELECT name,active,merged_into_id FROM places WHERE country='JP' AND id=%s", (pid,)).fetchone()
        if row != (name, True, None):
            raise ValueError(f"Unexpected identity for {pid}")

    add(32744, supersede(conn, 32744, ["opening_hours","last_entry"], "source_ref LIKE %s", "%yakan-haikan%"))
    add(32744, regular_hours(conn, 32744, [[360,1080]]*7, KYO, "일반 참배 06:00–18:00. 7·8월은 18:30까지. 특별 야간 관람은 별도.",
                            scope="regular_visit", exceptions="july_august_and_special_dates"))
    add(32744, claim(conn, 32744, "seasonal_hours", {"months":[7,8],"scope":"regular_visit","opens":360,"closes":1110},
                     KYO, "7·8월 폐문 시각 18:30"))
    add(16268, supersede(conn, 16268, ["opening_hours","closed_days"], "source_kind='OFFICIAL' AND source_ref<>%s", KAN))
    add(16268, regular_hours(conn, 16268, [[],[600,1080],[600,1080],[600,1080],[600,1200],[600,1200],[600,1080]],
                           KAN, "전시 구역 정기 시간. 휴일 월요일에는 개관하고 직후 평일에 휴관.", scope="exhibition_zone"))
    add(16268, claim(conn, 16268, "facility_hours",
                     {"scope":"exchange_zone","opens":540,"closes":1320,"ticket_required":False,"exceptions":"일부 구역 및 연말연시"},
                     KAN, "교류 구역 안내"))
    add(16268, claim(conn, 16268, "ticket_sales", {"opens":570,"before_close":30,"scope":"exhibition_zone"},
                     KAN, "관람 종료와 구분된 매표 시간"))
    for pid, source, windows, text in (
        (40932, SHIKI, [{"months":[11,12],"scope":"viewing_area","opens":550,"closes":990},
                       {"months":[1],"scope":"viewing_area","opens":520,"closes":990},
                       {"months":[1],"scope":"alpaca_ranch","opens":520,"closes":960}],
         "전망 꽃밭과 알파카 목장 운영시간을 구분. 겨울 액티비티는 적설 상황 확인."),
        (41770, TOMITA, [{"scope":"winter_facilities","condition":"by facility and date"}],
         "겨울 안내는 본원과 개별 시설을 구분. 확인한 불특정 날짜에 전체 운영시간을 적용하지 않는다."),
    ):
        add(pid, supersede(conn,pid,["opening_hours","last_entry"],"source_kind='OFFICIAL'"))
        add(pid, update(conn,pid,opening_hours=None,opening_hours_source=None))
        add(pid, claim(conn,pid,"seasonal_hours",{"windows":windows,"seasonal":True},source,text))
    for pid, source in ((3053,LOMBARD),(49299,HAPPINESS)):
        add(pid, claim(conn,pid,"venue_membership",{"parent_place_id":44602,"relation":"inside","requires_park_admission":True},
                       source,"USJ 운영사 파크 내 음식점 안내"))
        add(pid, claim(conn,pid,"meal_service",{"regular_meal":True,"verify_visit_date_hours":True},
                       source,"운영사에서 정규 한 끼 메뉴를 확인"))
    add(3053, claim(conn,3053,"menu",{"currency":"JPY","items":[{"name":"成人メインプレート","price":2800}],"verify_visit_date":True},
                    LOMBARD,"정규 메인 플레이트 게시가. 날짜별 운영 별도 확인."))
    add(49299, claim(conn,49299,"menu",{"currency":"JPY","items":[{"name":"ベーコンチーズ・バーガープレート","price":2400},
                     {"name":"キーマカレープレート","price":2200}],"regular_meal":True,"verify_visit_date":True},
                     HAPPINESS,"버거와 키마카레 플레이트 게시가."))
    for pid, source, stops in ((3053,LOMBARD,[900,900,900,900,1020,1020,900]),
                               (49299,HAPPINESS,[1170,1170,1200,1140,1200,1200,1170])):
        add(pid, claim(conn,pid,"dated_hours",
                       {"dates":{f"2026-12-{day:02d}":[660 if pid==3053 else 600,end]
                                 for day,end in enumerate(stops,1)},"timezone":"Asia/Tokyo"},
                       source,"운영사 2026-12-01~07 게시 회차"))
    add(9312, claim(conn,9312,"venue_membership",{"relation":"outside_park","site":"Universal CityWalk Osaka","requires_park_admission":False},
                    CITYWALK,"CityWalk 3·4층 공식 주소"))
    for pid, addr, source in ((10674,"岡山県玉野市宇野4-9-6","https://nijiiro-tamano.jp/udonnijiiro.html"),
                              (39718,"岡山県玉野市宇野1-38-1","https://www.unomachicoffee.com/shops.html")):
        add(pid, update(conn,pid,region="Tamano",address=addr))
        add(pid, claim(conn,pid,"administrative_area",{"municipality":"Tamano","prefecture":"Okayama","area":"Uno","mainland":True},
                       source,addr))
    add(14059, claim(conn,14059,"check_in",{"opens":900,"front_desk_24h":True,"contact_if_delayed":True},
                     "https://www.sanco-inn.co.jp/nagoya/agreement/","15시 이후. 예정 시각에 늦으면 연락."))
    add(36962, update(conn,36962,place_role="NOT_VISITABLE"))
    add(36962, claim(conn,36962,"lodging_type",{"type":"unstaffed_mountain_shelter","bookable_lodging":False,"capacity_approx":20},
                     SHELTER,"야쿠시마 세계유산센터의 무인 대피소 안내","OPEN_DATA"))
    add(15235, supersede(conn,15235,["opening_hours","last_entry","description"],"source_ref LIKE %s","https://www.knt.co.jp/%"))
    add(15235, update(conn,15235,opening_hours=None,opening_hours_source=None,
                      category="Landmarks and Outdoors > Historic District"))
    add(15235, claim(conn,15235,"venue_identity",{"scope":"district"},
                     "https://osaka-info.jp/spot/shinsekai/","상권·거리 전체 방문지","TOURISM"))
    add(20157, supersede(conn,20157,["opening_hours","last_entry","description","menu"],"source_ref=%s","https://nakaza-cuidaore.com/shop/pivot/"))
    bspeak = "https://b-speak.net/"
    add(21588, regular_hours(conn,21588,[[600,1020]]*7,bspeak,
                             "유후인 본점 10:00–17:00. 비정기 휴무와 영업 변경 확인.",exceptions="irregular_closures"))
    add(21588, claim(conn,21588,"menu",
                     {"currency":"JPY","items":[{"name":"Pロール プレーン（1本）","price":1620},
                                                {"name":"Pロール チョコ（1本）","price":1620}],
                      "aliases":["P-ROLL","ロールケーキ"],"service":"takeaway_dessert","regular_meal":False},
                     bspeak,"운영사 매장 판매 1롤 가격. 보냉백 제외."))
    add(21588, claim(conn,21588,"product_availability",{"product":"Pロール","can_sell_out":True,"fixed_cutoff":False},
                     bspeak,"조기 소진 가능, 고정 판매 종료 시각 미확인"))
    kakiya, merged_kakiya = record_miyajima_oyster_evidence(conn)
    add(47066, kakiya)
    add(49369, merged_kakiya)
    add(53950, supersede(conn,53950,["venue_identity"],"source_ref=%s","https://www.otaru-orgel.co.jp/j_main.html"))
    for pid, source in ((53940,"https://www.biei-hokkaido.jp/en/facility/shirahige-waterfalls"),
                        (53942,"https://www.japan.travel/en/spot/152/"),
                        (53946,"https://www.biei-hokkaido.jp/en/facility/shirogane-blue-pond"),
                        (53950,"https://otaru.gr.jp/shop/orgel-doh-mainbuilding")):
        add(pid, update(conn,pid,place_role="SIGHT"))
        add(pid, claim(conn,pid,"venue_identity",{"role":"SIGHT"},source,"운영사 또는 지역 관광기관의 대표 방문 대상 확인","TOURISM"))
    candidates = {}
    for row in CANDIDATES:
        pid, n = add_candidate(conn,row)
        add(pid,n)
        candidates[row[0]]=pid
        if row[2]=="센트레아 호텔":
            add(pid, claim(conn,pid,"check_in",{"opens":900},"https://www.meitetsu-gh.co.jp/centrairhotel/en/","호텔 체크인 15시부터."))
            add(pid, claim(conn,pid,"accessibility",{"schema":1,"features":[{"feature":"step_free_route","scope":"공항역과 터미널 연결 통로","state":"AVAILABLE","sourceField":"access","text":"운영사 안내상 단차 없는 통로"}]},
                          CENTRAIR,"접근 경로에 한정한 사실"))
        if row[2]=="컴포트 호텔 주부 국제공항":
            add(pid, claim(conn,pid,"check_in",{"opens":900,"checkout":600},
                          "https://www.choice-hotels.jp/hotel/centrair/images/hotelpamphlet-jp.pdf","공식 팸플릿 15시/10시"))
        if row[2]=="튜브 스퀘어":
            add(pid,claim(conn,pid,"front_desk_hours",{"available_24h":True,"scope":"terminal_capsule_lodging"},
                         CENTRAIR,"제1터미널 1층에서 24시간 이용 가능. 예약별 조건 및 빈 객실 확인."))
    return changed, candidates


def state(conn):
    row = conn.execute("""SELECT (SELECT count(*) FROM places),
          (SELECT count(*) FROM itinerary_steps),
          (SELECT count(*) FROM places WHERE embedding IS NOT NULL),
          (SELECT count(*) FROM place_source_refs),
          (SELECT count(*) FROM place_fact_claims WHERE superseded_at IS NULL)""").fetchone()
    return dict(zip(("places","itinerary_steps","embeddings","source_refs","active_claims"),row))


def main():
    with psycopg.connect(host="127.0.0.1", dbname=SNAPSHOT, user="weShg", password=os.environ["DB_PASSWORD"]) as conn:
        if conn.execute("SELECT current_database()").fetchone() != (SNAPSHOT,):
            raise ValueError("Wrong database")
        before = state(conn)
        changes, candidates = apply(conn)
        after = state(conn)
        rerun, confirmed = apply(conn)
        repeated = state(conn)
        if before["embeddings"] != after["embeddings"] or before["itinerary_steps"] != after["itinerary_steps"]:
            raise ValueError("Existing embeddings or itinerary references changed")
        if any(rerun.values()) or after != repeated or confirmed != candidates:
            raise ValueError("Replay was not idempotent")
        print(json.dumps({"before":before,"after":after,"candidate_ids":candidates,"writes_by_place":changes,
                          "rerun_writes":sum(rerun.values())},ensure_ascii=False,indent=2))


if __name__ == "__main__":
    sys.exit(main())
