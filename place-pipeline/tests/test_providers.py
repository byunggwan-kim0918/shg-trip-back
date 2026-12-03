"""NAVER API HUB 지역·이미지 판정, Hot Pepper 칸 조회·매칭, 공용 한도에서 멈추기."""
import json

import pytest

from pipeline.web import hotpepper, naver, search


def test_naver_hub_uses_hub_host_and_both_key_headers(monkeypatch):
    monkeypatch.setenv("NAVER_HUB_CLIENT_ID", "id")
    monkeypatch.setenv("NAVER_HUB_CLIENT_SECRET", "secret")
    request = search.NaverApi(opener=object()).request("경복궁 종로구")
    assert request.full_url.startswith("https://naverapihub.apigw.ntruss.com/search/v1/webkr?")
    assert request.get_header("X-ncp-apigw-api-key-id") == "id" and request.get_header("X-ncp-apigw-api-key") == "secret"
    assert search.NaverBlog(opener=object()).request("x").full_url.startswith(search.NAVER_HUB + "blog?")


def test_naver_local_takes_the_same_name_nearby_and_ignores_other_shops():
    target = {"name": "명동교자", "name_ko": None, "latitude": 37.5636, "longitude": 126.9857}
    items = [{"title": "<b>명동교자</b> 본점", "link": "http://www.mdkj.co.kr", "category": "한식>칼국수",
              "mapx": "1269857100", "mapy": "375636300"},
             {"title": "명동교자 분점", "link": "http://far.example", "mapx": "1270100000", "mapy": "375800000"},
             {"title": "명동칼국수", "link": "http://other.example", "mapx": "1269857000", "mapy": "375636000"}]
    website, category, meters = naver.local_match(target, items)
    assert website == "http://www.mdkj.co.kr" and category.startswith("한식") and meters < 10


def test_naver_local_without_homepage_is_a_match_without_url():
    target = {"name": "어느식당", "latitude": 37.5, "longitude": 127.0}
    assert naver.local_match(target, [{"title": "어느식당", "link": "", "mapx": "1270000000", "mapy": "375000000"}])[0] is None


def test_naver_image_keeps_only_pictures_on_the_place_own_site():
    items = [{"link": "https://img.museum.example.kr/main.jpg", "sizewidth": "1200", "sizeheight": "800"},
             {"link": "https://blogfiles.pstatic.net/a.jpg", "sizewidth": "1200", "sizeheight": "800"}]
    items.append({"link": "https://museum.example.kr/common/logo.png", "sizewidth": "800", "sizeheight": "800"})
    found = naver.image_candidates(items, {"museum.example.kr": "https://museum.example.kr/"})
    assert [c.url for c in found] == ["https://img.museum.example.kr/main.jpg"] and found[0].width == 1200
    assert found[0].credit == "museum.example.kr" and found[0].page_url == "https://museum.example.kr/"
    # place_images.match_basis는 VARCHAR(24)라 넘으면 수집 묶음 전체가 실패한다.
    assert len(found[0].match_basis) <= 24


class FakeClient:
    def __init__(self, responses, budget=None):
        self.responses, self.calls, self.params, self.stopped = responses, 0, [], None
        self.budget = budget

    def get(self, params):
        if self.budget is not None and self.calls >= self.budget:
            self.stopped = "budget_exhausted"
            return None
        self.calls += 1
        self.params.append(params)
        return self.responses(params)


def shop(i, name, lat, lng):
    return {"id": f"J{i:08d}", "name": name, "lat": lat, "lng": lng, "open": "月～金: 11:00～22:00", "close": "日",
            "budget": {"average": "3000円"}, "urls": {"pc": f"https://www.hotpepper.jp/strJ{i:08d}/"}}


def test_crowded_cell_is_split_instead_of_paging_through_thousands():
    def responses(params):
        if params["range"] == hotpepper.CELL_RANGE:
            return {"results_available": 5000, "shop": []}
        return {"results_available": 2, "shop": [shop(1, "a", 35.0, 135.0), shop(2, "b", 35.0, 135.0)]}
    client = FakeClient(responses)
    shops = hotpepper.area_shops(client, 35.0, 135.0)
    assert client.calls == 5 and {p["range"] for p in client.params[1:]} == {4} and len(shops) == 2


def test_cell_pages_until_all_shops_are_read():
    def responses(params):
        start = params["start"]
        return {"results_available": 250, "shop": [shop(n, f"s{n}", 35.0, 135.0) for n in range(start, min(start + 100, 251))]}
    client = FakeClient(responses)
    assert len(hotpepper.area_shops(client, 35.0, 135.0)) == 250 and client.calls == 3


def test_budget_exhaustion_stops_the_cell_without_partial_result():
    client = FakeClient(lambda p: {"results_available": 250, "shop": []}, budget=1)
    assert hotpepper.area_shops(client, 35.0, 135.0) is None and client.stopped == "budget_exhausted"


def test_shop_matches_the_same_name_or_branch_name_close_by():
    places = [{"id": 1, "name": "鳥貴族", "lat": 35.6900, "lon": 139.7000},
              {"id": 2, "name": "らーめん山田", "lat": 35.6000, "lon": 139.6000}]
    shops = [shop(1, "鳥貴族 新宿東口店", 35.69002, 139.70002), shop(2, "らーめん山田", 35.6050, 139.6000),
             shop(3, "鳥貴族 渋谷店", 35.6580, 139.7016)]
    found = hotpepper.match(shops, places)
    assert [(p, s["id"], basis) for p, s, basis, _ in found] == [(1, "J00000001", "hotpepper_name_branch")]


def test_kept_payload_is_the_response_values_unchanged():
    raw = shop(1, "店", 35.0, 135.0) | {"coupon_urls": {"pc": "x"}, "ktai_coupon": 0}
    kept = hotpepper.kept(raw)
    assert "coupon_urls" not in kept and kept["open"] == raw["open"] and kept["budget"] == raw["budget"]
    assert json.loads(json.dumps(kept, ensure_ascii=False)) == kept


def test_per_minute_limit_waits_but_daily_limit_stops(monkeypatch):
    class Budget:
        def __init__(self, answers):
            self.answers = list(answers)

        def try_take(self, provider):
            return self.answers.pop(0)
    slept = []
    monkeypatch.setattr(hotpepper.time, "sleep", slept.append)
    monkeypatch.setenv("HOTPEPPER_API_KEY", "k")
    client = hotpepper.Client(budget=Budget(["day"]), opener=object())
    assert client.get({}) is None and client.stopped == "budget_day" and slept == []
    client = hotpepper.Client(budget=Budget(["minute", "day"]), opener=object())
    assert client.get({}) is None and client.stopped == "budget_day" and len(slept) == 1


def test_opendata_takes_the_newest_version_of_each_table_and_lists_older_ones():
    from pipeline.web import opendata
    page = {"result": {"count": 1, "results": [{"resources": [
        {"format": "CSV", "url": "https://x/473502_tourism_20221228.csv", "last_modified": "2022-12-28T00:00:00"},
        {"format": "CSV", "url": "https://x/473502_tourism.csv", "last_modified": "2024-05-01T00:00:00"},
        {"format": "CSV", "url": "https://x/473502_culture.csv", "last_modified": "2021-01-01T00:00:00"},
        {"format": "PDF", "url": "https://x/a.pdf", "last_modified": "2025-01-01T00:00:00"}]}]}}
    current, older = opendata.catalog_resources("https://c", ["観光施設一覧"], lambda u: page)
    assert current == ["https://x/473502_culture.csv", "https://x/473502_tourism.csv"]
    assert older == {"https://x/473502_tourism_20221228.csv": "https://x/473502_tourism.csv"}


def test_opendata_file_without_the_standard_columns_is_not_counted_as_read():
    from pipeline.web import opendata
    with pytest.raises(ValueError):
        opendata.read_csv("<html>メンテナンス中</html>".encode())
    with pytest.raises(ValueError):
        opendata.read_csv("名前,住所\nA,B\n".encode())
    assert opendata.read_csv("名称,緯度,経度\n城,35.0,135.0\n".encode())[0]["名称"] == "城"


def test_opendata_stops_after_repeated_refusals_and_keeps_the_task_failed(monkeypatch):
    from types import SimpleNamespace
    from pipeline.web import opendata
    monkeypatch.setattr(opendata.time, "sleep", lambda s: None)
    urls = [f"https://x/{i}.csv" for i in range(10)]
    asked = []

    def fetch(url):
        if "package_search" in url:
            return json.dumps({"result": {"count": 10, "results": [{"resources": [{"format": "CSV", "url": u}]} for u in urls]}})
        asked.append(url)
        raise opendata.Refused("403")
    result = SimpleNamespace(fetchall=lambda: [], fetchone=lambda: None, rowcount=0)
    store = SimpleNamespace(conn=SimpleNamespace(execute=lambda *a: result))
    config = SimpleNamespace(code="JP", raw={"opendata": {"catalogs": ["https://c"], "titles": ["t"]}})
    try:
        opendata.run(store, config, fetch=fetch, log=lambda m: None)
        raise AssertionError("실패로 끝나야 한다")
    except RuntimeError:
        pass
    assert len(asked) == opendata.MAX_REFUSALS


def _pdf(text):
    """글자 층 하나짜리 최소 PDF."""
    stream = f"BT /F1 12 Tf 50 750 Td ({text}) Tj ET".encode()
    objects = [b"<< /Type /Catalog /Pages 2 0 R >>", b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
               b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>",
               b"<< /Length %d >>\nstream\n" % len(stream) + stream + b"\nendstream",
               b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"]
    out, offsets = b"%PDF-1.4\n", []
    for i, obj in enumerate(objects, 1):
        offsets.append(len(out))
        out += b"%d 0 obj\n" % i + obj + b"\nendobj\n"
    xref = len(out)
    out += b"xref\n0 %d\n0000000000 65535 f \n" % (len(objects) + 1) + b"".join(b"%010d 00000 n \n" % o for o in offsets)
    return out + b"trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n" % (len(objects) + 1, xref)


def test_pdf_text_becomes_page_lines_for_the_same_extractors():
    import pytest
    pytest.importorskip("pypdf")  # requirements-web.txt 전용 의존성이라 기본 설치(requirements.txt)에는 없다.
    from pipeline.web import fetch, run
    response = fetch.Response("https://x.jp/menu.pdf", "https://x.jp/menu.pdf", 200, fetch.PDF_TYPE, _pdf("Open 9:00-17:00"))
    page = run.page_of(response)
    assert page is not None and any("9:00-17:00" in line for line in page.lines)
    assert run.page_of(fetch.Response("u", "u", 200, fetch.PDF_TYPE, b"not a pdf")) is None


def _atp(name, lat, lon, brand, branch=None, amenity="fast_food", hours="Mo-Su 10:00-22:00"):
    props = {"brand": brand, "branch": branch, "amenity": amenity, "opening_hours": hours, "name": name}
    return ("spider_kr", {"id": name, "geometry": {"type": "Point", "coordinates": [lon, lat]}, "properties": props})


def test_atp_branch_needs_brand_and_branch_or_the_same_point():
    from pipeline.web import atp
    places = [{"id": 1, "name": "롯데리아 강릉내곡점", "latitude": 37.7000, "longitude": 128.9000, "place_role": "MEAL"},
              {"id": 2, "name": "松屋銀座", "latitude": 35.6720, "longitude": 139.7650, "place_role": "SHOPPING"},
              {"id": 3, "name": "からあげや 松山ドンキホーテ店", "latitude": 33.8400, "longitude": 132.7700, "place_role": "MEAL"},
              {"id": 4, "name": "Cupping Room", "latitude": 37.5000, "longitude": 127.0000, "place_role": "CAFE"}]
    feats = [_atp("롯데리아", 37.7005, 128.9000, "롯데리아", "강릉내곡"),
             _atp("松屋", 35.6721, 139.7651, "松屋"),
             _atp("ドン・キホーテ", 33.8401, 132.7701, "ドン・キホーテ", "松山", amenity=None),
             _atp("CU", 37.5000, 127.0001, "CU", "역삼", amenity=None)]
    assert [p["id"] for p, _, _ in atp.match(feats, places)] == [1]


def test_atp_skips_features_without_coordinates():
    import json as _json
    import tempfile
    from pipeline.web import atp
    with tempfile.NamedTemporaryFile("w", suffix=".geojson", delete=False) as f:
        _json.dump({"features": [{"geometry": {"type": "Point", "coordinates": None}, "properties": {"brand": "x"}},
                                 {"geometry": {"type": "Point", "coordinates": [127.0, 37.0]}, "properties": {"brand": "y"}}]}, f)
    assert [ft["properties"]["brand"] for _, ft in atp.features(f.name)] == ["y"]


def test_dns_failure_of_the_hub_is_one_failed_call_not_a_crashed_chunk(monkeypatch):
    from pipeline.web.fetch import UnknownHost
    monkeypatch.setenv("NAVER_HUB_CLIENT_ID", "id")
    monkeypatch.setenv("NAVER_HUB_CLIENT_SECRET", "secret")

    class Store:
        conn = None

        def cached_search(self, *a):
            return None

        def save_search(self, *a):
            pass

        def provider_usable(self, *a, **k):
            return True

        def record_provider(self, *a, **k):
            pass

    class Opener:
        def open(self, *a, **k):
            raise UnknownHost("이름 풀이 실패: naverapihub.apigw.ntruss.com")

    class Budget:
        def take(self, provider):
            return True
    call = naver.HubCall(Store(), "naver_local", "KR", 10, Budget(), Opener(), interval=0)
    items, status = call.get("local", {"query": "q"}, "q")
    assert items is None and status != "OK"
