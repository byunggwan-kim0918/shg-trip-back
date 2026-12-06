import io
from collections import Counter
import struct
import urllib.error

import pytest

from pipeline import countries
from pipeline.web import discover, excerpt, facts, fetch, hosts, images, match, search
from pipeline.web.parse import looks_script_rendered, parse


class _FreeBudget:
    def take(self, provider):
        return True


def claims(html, country="JP"):
    return {c.field: c.value for c in facts.extract(parse(html), country)}


def all_days(window):
    return {d: [window] for d in facts.DAYS}


class TestParse:
    def test_table_cell_paragraphs_stay_on_one_line(self):
        page = parse("<table><tr><th>拝観時間</th><td><p>6:00～18:00</p><p>（夏期は18:30まで）</p></td></tr></table>")
        assert page.lines == ["拝観時間 | 6:00～18:00 （夏期は18:30まで）"]

    def test_definition_list_pairs(self):
        page = parse("<dl><dt>休館日</dt><dd>なし</dd><dt>料金</dt><dd><p>大人 500円</p></dd></dl>")
        assert page.lines == ["休館日 | なし", "料金 | 大人 500円"]

    def test_json_ld_graph_and_meta(self):
        page = parse('<head><meta property="og:image" content="/a.jpg"><script type="application/ld+json">'
                     '{"@graph":[{"@type":"Museum","name":"X"}]}</script></head>')
        assert page.meta["og:image"] == "/a.jpg"
        assert page.json_ld == [{"@type": "Museum", "name": "X"}]

    def test_script_only_page_needs_rendering(self):
        page = parse("<html><body><div id=app></div><script>" + "x" * 30000 + "</script></body></html>")
        assert looks_script_rendered(page, 30100)


class TestHours:
    def test_full_width_digits_and_last_entry_before_close(self):
        got = claims("<p>開館時間：９：３０～１７：００（入館は閉館の30分前まで）</p>")
        assert got["opening_hours"]["days"] == all_days([570, 1020])
        assert got["last_entry"] == {"before_close": 30}

    def test_split_shifts_stay_as_separate_windows(self):
        got = claims("<p>営業時間</p><p>月～金 11:00～14:00 / 17:00～22:00</p><p>土日祝 11:00～22:00</p>")
        assert got["opening_hours"]["days"]["mon"] == [[660, 840], [1020, 1320]]
        assert got["opening_hours"]["days"]["sat"] == [[660, 1320]]

    def test_weekday_specific_hours(self):
        got = claims("<p>営業時間 火曜日〜日曜日 12時~22時 月曜日 18時~22時</p>")
        assert got["opening_hours"]["days"]["mon"] == [[1080, 1320]]
        assert got["opening_hours"]["days"]["tue"] == [[720, 1320]]

    def test_am_pm_and_half_hour(self):
        assert claims("<p>営業時間 午前10時～午後5時</p>")["opening_hours"]["days"]["mon"] == [[600, 1020]]
        assert claims("<p>営業時間 10時～17時半</p>")["opening_hours"]["days"]["mon"] == [[600, 1050]]
        assert claims("<p>영업시간 오전 11시 ~ 오후 9시 30분</p>", "KR")["opening_hours"]["days"]["sun"] == [[660, 1290]]

    def test_special_opening_is_scoped_and_reversed_morning_hours_are_rejected(self):
        special = claims("<title>秋の夜間特別拝観</title><p>拝観時間 17:30～21:00</p>"
                         "<p>入館は閉館の30分前まで</p>")
        assert special["opening_hours"]["partial"]
        assert special["last_entry"]["partial"]
        assert "opening_hours" not in claims("<p>開館時間 08:30～08:00</p>")
        assert not claims("<title>開門時間</title><p>拝観時間 06:00～18:00</p>")["opening_hours"].get("partial")

    def test_district_does_not_inherit_component_hours(self):
        page = parse("<p>営業時間 10:00～20:00</p><p>料金: 大人 500円</p>")
        claims_by_field = {claim.field for claim in facts.extract(page, "JP", category="Place > Historic District")}
        assert "opening_hours" not in claims_by_field
        assert hosts.HostKinds().kind("https://www.knt.co.jp/meito/sp/shinsekai/") == "LISTING"

    def test_overnight(self):
        assert claims("<p>営業時間 17:00～翌2:00</p>")["opening_hours"]["days"]["fri"] == [[1020, 1560]]

    def test_reception_hours_are_not_opening_hours(self):
        assert "opening_hours" not in claims("<p>受付時間 9:00-18:00</p>")

    def test_korean_label_and_entry_deadline(self):
        got = claims("<dl><dt>이용시간</dt><dd>09:00~18:00 (입장마감 17:00)</dd></dl>", "KR")
        assert got["opening_hours"]["days"]["wed"] == [[540, 1080]]
        assert got["last_entry"] == {"minute": 1020}


class TestEnglishGuidePages:
    def test_bare_hours_and_closed_labels_on_their_own_lines(self):
        got = claims("<p>Hours</p><p>9:00 to 17:00</p><p>Closed</p><p>No closing days</p>")
        assert got["opening_hours"]["days"]["mon"] == [[540, 1020]] and got["closed_days"]["none"]

    def test_closed_inside_a_sentence_is_not_a_label_and_ratings_are_not_menus(self):
        got = claims("<p>Experience the temple before it is closed to visitors on some days</p>"
                     "<p>★★★★★ 4,520</p><p>★★★★ 3,100</p><p>★★★ 2,900</p>")
        assert "closed_days" not in got and "menu" not in got


class TestHoursFormats:
    def test_holiday_eve_is_not_sunday(self):
        got = claims("<p>営業時間 | 火~土、祝日、祝前日: 17:00~23:00 (料理L.O. 21:45) 日: 17:00~22:00</p>")["opening_hours"]
        assert got["days"]["tue"] == [[1020, 1380]] and got["days"]["sun"] == [[1020, 1320]]
        assert "mon" not in got["days"]

    def test_adjacent_kanji_weekdays_and_words_with_day_characters(self):
        got = claims("<p>営業時間:月火水木金 11:00~19:00 定休日:土日祝</p>")["opening_hours"]["days"]
        assert got["fri"] == [[660, 1140]] and got["sat"] == []
        assert claims("<p>営業時間 日本料理 11:00~14:00</p>")["opening_hours"]["days"]["mon"] == [[660, 840]]
        assert not claims("<table><tr><th>営業期間</th><td>営業時間:10:00~17:00</td></tr></table>")[
            "opening_hours"]["seasonal"]

    def test_weekday_and_weekend_groups(self):
        got = claims("<p>営業時間 | 平日 11:00~20:00 土日祝 10:00~20:00</p>")["opening_hours"]["days"]
        assert got["mon"] == [[660, 1200]] and got["sun"] == [[600, 1200]]

    def test_trailing_am_pm_and_day_table_rows(self):
        html = "<p>영업 시간</p><p>요일 | 영업 시간</p><p>월요일 | 6:30 AM - 9:30 PM</p><p>화요일 | 10:30 AM - 8:00 PM</p>"
        got = claims(html, "KR")["opening_hours"]["days"]
        assert got["mon"] == [[390, 1290]] and got["tue"] == [[630, 1200]]

    def test_japanese_from_until_and_morning_night_markers(self):
        assert claims("<p>【営業時間】</p><p>平日18時00分より23時まで</p>")["opening_hours"]["days"]["fri"] == [[1080, 1380]]
        assert claims("<p>営業時間 朝9時30分~夜 8時</p>")["opening_hours"]["days"]["sat"] == [[570, 1200]]

    def test_closed_markers_before_or_after_days(self):
        got = claims("<p>Opening Hours</p><p>Wed-Sun, 13:00-19:00</p><p>(Closed on Mondays, Tuesdays)</p>", "KR")
        assert got["opening_hours"]["days"]["mon"] == [] and got["opening_hours"]["days"]["wed"] == [[780, 1140]]
        got = claims("<p>운영시간 | MON - FRI AM 10:00 - 18:00 SAT, SUN, HOLIDAY OFF</p>", "KR")["opening_hours"]["days"]
        assert got["fri"] == [[600, 1080]] and got["sat"] == []

    def test_break_time_splits_the_window(self):
        got = claims("<p>영업시간 매일 11:00 ~ 22:00 / 15:00 - 17:00 브레이크 타임</p>", "KR")["opening_hours"]["days"]
        assert got["mon"] == [[660, 900], [1020, 1320]]

    def test_zero_width_space_and_dash_variants(self):
        got = claims("<p>관람시간</p><p>​화요일―일요일</p><p>오전 11시―오후 7시</p>", "KR")["opening_hours"]["days"]
        assert "mon" not in got and got["tue"] == [[660, 1140]]

    def test_office_and_terms_hours_are_not_place_hours(self):
        assert "opening_hours" not in claims("<p>고객센터 운영시간 / 평일 09:00~18:00</p>", "KR")
        assert "opening_hours" not in claims("<p>제14조(서비스 이용시간) 연중무휴 1일 24시간</p>", "KR")
        assert "opening_hours" not in claims("<p>年末年始営業時間のお知らせ 12/31 10:00~15:00</p>")

    def test_next_label_on_the_same_line_is_another_facility(self):
        got = claims("<p>[성당 개방시간] 05:30~21:00 [사무실 운영시간] 월 휴무, 화~금 09:00~19:00</p>", "KR")
        assert got["opening_hours"]["days"]["mon"] == [[330, 1260]]


class TestDatesAreNotWeekdays:
    def test_month_names_are_not_mondays(self):
        got = claims("<p>開館時間 4月〜9月 9:00〜17:30 10月〜3月 9:00〜16:30</p>")["opening_hours"]
        assert got["days"] == all_days([540, 1050]) and got["seasonal"]

    def test_one_off_closure_is_not_a_weekly_sunday(self):
        assert "closed_days" not in claims("<p>2026/12/15(火)は終日休業いたします。</p>")

    def test_weekday_hours_notice_is_not_a_closure(self):
        assert "closed_days" not in claims("<p>お休みのお知らせ 平日15〜22時30分 土曜日 祝日12〜22時</p>")

    def test_year_end_closure_keeps_the_weekly_day(self):
        got = claims("<p>休館日 火曜日(祝日の場合は翌日) 年末年始(12月28日~1月4日)</p>")["closed_days"]
        assert got["days"] == ["tue"] and not got["seasonal"]


class TestScope:
    def test_subfacility_hours_are_skipped(self):
        assert "opening_hours" not in claims("<p>ミュージアムショップ 営業時間 9:30~17:00</p>")
        assert claims("<p>ミュージアムショップ 営業時間 9:30~17:00</p><p>開館時間 9:00~18:00</p>")[
            "opening_hours"]["days"]["mon"] == [[540, 1080]]

    def test_single_season_hours_are_partial(self):
        assert claims("<p>11〜12月の営業時間 9:10〜16:30</p>")["opening_hours"]["partial"]
        got = claims("<p>開館時間 4月〜9月 9:00〜17:30 10月〜3月 9:00〜16:30</p>")["opening_hours"]
        assert "partial" not in got
        exception_after = claims("<p>拝観時間 月曜日~金曜日 午前10時~午後5時 (11、12、3月は午後4時まで)</p>")
        assert "partial" not in exception_after["opening_hours"]


class TestClosedDays:
    def test_weekly_with_holiday_exception_keeps_the_weekday(self):
        got = claims("<p>休館日：月曜日（祝日の場合は翌日）、年末年始</p>")["closed_days"]
        assert got["days"] == ["mon"]

    def test_numbered_weeks_are_not_weekly_closures(self):
        got = claims("<p>定休日 第2・第4火曜日</p>")["closed_days"]
        assert got["days"] == [] and got["irregular"]

    def test_seasonal_exception_is_marked(self):
        got = claims("<p>【定休日】 木曜日( 1月 ~ 3月中旬は水・木曜定休、8月は無休 )</p>")["closed_days"]
        assert got["days"] == ["thu"] and got["seasonal"]

    def test_open_all_year(self):
        assert claims("<p>休館日 年中無休</p>")["closed_days"]["none"]

    def test_inline_closure_after_hours(self):
        assert claims("<p>開館時間 9:00～17:00 月曜休館</p>")["closed_days"]["days"] == ["mon"]
        assert claims("<p>운영 09:00~18:00, 매주 화요일 휴관</p>", "KR")["closed_days"]["days"] == ["tue"]
        assert claims("<p>영업시간 : 11:40~ 매주 화요일 정기휴무</p>", "KR")["closed_days"]["days"] == ["tue"]
        assert claims("<p>Market Open: from 9:00 am to 6:00 pm (closed Sunday)</p>", "KR")["closed_days"]["days"] == ["sun"]


class TestFeesAndOthers:
    def test_adult_fee(self):
        assert claims("<p>拝観料 大人 400円 / 小中学生 200円</p>")["admission_fee"]["amount"] == 400
        assert claims("<p>입장료 성인 3,000원, 청소년 1,500원</p>", "KR")["admission_fee"] == {
            "amount": 3000, "currency": "KRW", "free": False, "label": "성인"}

    def test_menu_with_price_on_the_next_line(self):
        html = ("<p>＜スペシャルペアリングセット＞</p><p>3,080円（税込）</p><p>甲州名物とりのモツ煮</p><p>1,045円（税込）</p>"
                "<p>紅鱒のマリネ</p><p>1,320円（税込）</p><p>予算 | 4001～5000円</p>")
        items = claims(html)["menu"]["items"]
        assert [i["price"] for i in items] == [3080, 1045, 1320] and items[1]["name"] == "甲州名物とりのモツ煮"

    def test_parking_fee_is_not_admission(self):
        assert "admission_fee" not in claims("<p>駐車料金 大人 500円</p>")

    def test_menu_price_range_parking_phone(self):
        got = claims("<p>ラーメン 900円</p><p>チャーシュー麺 1,200円</p><p>餃子 450円</p><p>予算 ¥1,000～¥1,999</p>"
                     "<p>駐車場：なし</p><p>TEL 075-123-4567</p>")
        assert [i["name"] for i in got["menu"]["items"]] == ["ラーメン", "チャーシュー麺", "餃子"]
        assert got["price_range"] == {"min": 1000, "max": 1999, "currency": "JPY"}
        assert got["parking"] == {"available": False}
        assert got["phone"] == {"number": "075-123-4567"}

    def test_json_ld_opening_hours_specification(self):
        html = ('<script type="application/ld+json">{"@type":"Restaurant","telephone":"03-1234-5678",'
                '"openingHoursSpecification":[{"dayOfWeek":["Monday","Tuesday"],"opens":"11:00","closes":"21:00"},'
                '{"dayOfWeek":"https://schema.org/Sunday","opens":"00:00","closes":"00:00"}]}</script>')
        got = claims(html)
        assert got["opening_hours"]["days"] == {"mon": [[660, 1260]], "tue": [[660, 1260]], "sun": []}
        assert got["phone"] == {"number": "03-1234-5678"}


class TestFreshness:
    def test_old_pages_mark_values_stale(self):
        html = "<p>2017년 5월 25일</p><p>영업시간 오전 9시부터 오후 6시까지</p>"
        got = {c.field: c.value for c in facts.extract(parse(html), "KR", today_year=2026)}
        assert got["opening_hours"]["stale"]

    def test_recent_pages_are_not_stale(self):
        html = "<p>2026年4月1日更新</p><p>営業時間 10:00～18:00</p>"
        got = {c.field: c.value for c in facts.extract(parse(html), "JP", today_year=2026)}
        assert "stale" not in got["opening_hours"]


class TestHostsAndMatch:
    def test_kinds(self):
        kinds = hosts.HostKinds()
        assert kinds.kind("https://www.kiyomizudera.or.jp/") == "OFFICIAL"
        assert kinds.kind("https://www.city.kyoto.lg.jp/a") == "TOURISM"
        assert kinds.kind("https://www.kyoto-kankou.or.jp/info") == "TOURISM"
        assert kinds.kind("https://tabelog.com/kyoto/A2601") == "LISTING"
        assert kinds.kind("https://www.hotpepper.jp/strJ000824404/") == "API_ONLY"
        assert kinds.kind("https://maps.apple.com/place?x") == "LISTING"
        assert kinds.kind("https://www.instagram.com/x") == "SNS"

    def test_translated_listing_pages_use_the_original_language_page(self):
        assert hosts.canonical("https://tabelog.com/kr/hokkaido/A0105/A010501/1010279/") == \
            "https://tabelog.com/hokkaido/A0105/A010501/1010279/"
        assert hosts.canonical("https://tabelog.com/tokyo/A1301/") == "https://tabelog.com/tokyo/A1301/"

    def test_naver_blog_posts_use_the_mobile_page(self):
        assert hosts.canonical("https://blog.naver.com/abc/224473192536") == "https://m.blog.naver.com/abc/224473192536"
        assert hosts.canonical("https://blog.naver.com/abc") == "https://blog.naver.com/abc"

    def test_canonical_drops_tracking(self):
        assert hosts.canonical("www.Example.com/a?utm_source=x&id=3&srsltid=Z#f") == "http://www.example.com/a?id=3"

    def test_name_in_title_confirms(self):
        page = parse("<title>高野山宿坊 清浄心院【公式】</title><p>本文</p>")
        assert match.score(page, ["清浄心院"], "OFFICIAL").confirmed

    def test_spaced_name_tokens_in_title_confirm(self):
        page = parse("<title>インド料理店サプナ（姫路）公式サイト</title>")
        assert match.score(page, ["インド料理 サプナ"], "OFFICIAL").confirmed

    def test_other_company_is_not_confirmed(self):
        page = parse("<title>株式会社ソフト | 富山のシステム開発</title><p>会社概要</p>")
        assert not match.score(page, ["ソフトハウス"], "OFFICIAL").confirmed

    def test_listing_page_needs_name_in_heading(self):
        page = parse("<title>富良野のおすすめ洋食10選</title><p>洋食や 純平 …</p>")
        assert not match.score(page, ["洋食や 純平"], "LISTING").confirmed

    def test_other_business_naming_the_place_as_location_is_not_confirmed(self):
        page = parse("<title>大松水産株式会社 | 金沢、近江町市場の鮮魚専門店 通信販売サイト</title>")
        m = match.score(page, ["近江町市場"], "OFFICIAL")
        assert not m.confirmed and m.score <= match.OTHER_ENTITY_CAP

    def test_place_named_after_the_separator_is_still_confirmed(self):
        page = parse("<title>展望花畑 四季彩の丘｜北海道美瑛町の観光ガーデン</title>")
        assert match.score(page, ["四季彩の丘"], "OFFICIAL").confirmed

    def test_chain_home_without_branch_is_not_confirmed(self):
        page = parse("<title>天然とんこつラーメン 一蘭</title><p>店舗一覧</p>")
        assert not match.score(page, ["一蘭 天神西通り店"], "OFFICIAL", chain=True).confirmed


class TestSearchParse:
    def test_provider_stops_after_consecutive_blocks(self):
        calls = []

        class Opener:
            def open(self, request, timeout):
                calls.append(request.full_url)
                raise urllib.error.HTTPError(request.full_url, 403, "x", {}, None)

        provider = search.DuckDuckGo(opener=Opener(), interval=0)
        statuses = [provider.search(f"q{i}")[1] for i in range(5)]
        assert statuses == ["BLOCKED"] * search.MAX_CONSECUTIVE_BLOCKS + ["SKIPPED"] * 2
        assert len(calls) == search.MAX_CONSECUTIVE_BLOCKS

    def test_router_fails_over_and_uses_cache_first(self):
        class Store:
            def __init__(self):
                self.cache, self.states, self.saved = {}, [], []

            def cached_search(self, provider, query):
                return self.cache.get((provider, query))

            def provider_usable(self, provider, limit, usage_key=None, zone="UTC"):
                return provider != "resting"

            def record_provider(self, provider, status, hours, usage_key=None, zone="UTC"):
                self.states.append((provider, status))

            def save_search(self, provider, query, results, status):
                self.saved.append((provider, query, status))

        class Fake(search.Provider):
            def __init__(self, name, status, available=True):
                super().__init__(opener=object(), interval=0)
                self.name, self._status, self._available = name, status, available

            def available(self):
                return self._available

            def _search(self, query):
                return ([{"url": "https://x.example/", "title": "x"}] if self._status == "OK" else []), self._status

        store = Store()
        router = search.Router(store, "JP", budget=_FreeBudget(), providers=[Fake("api", "OK", available=False), Fake("resting", "OK"),
                                                       Fake("blocked", "BLOCKED"), Fake("ok", "OK")])
        assert router.search("q")[0] == "ok"
        assert store.states == [("blocked", "BLOCKED"), ("ok", "OK")]
        store.cache[("blocked", "q2")] = ([{"url": "https://c.example/"}], "OK")
        assert router.search("q2")[:2] == ("blocked", [{"url": "https://c.example/", "provider": "blocked"}])
        store.cache[("ok", "q3")] = ([{"url": "https://c.example/"}, {"url": "https://d.example/"}], "OK")
        store.cache[("blocked", "q3")] = ([{"url": "https://c.example/"}], "OK")
        names, merged, status = router.search("q3", fanout=2)
        assert names == "blocked,ok" and [r["url"] for r in merged] == ["https://c.example/", "https://d.example/"]

    def test_engine_redirect_links_are_unwrapped(self):
        assert search.unwrap("//duckduckgo.com/l/?uddg=https%3A%2F%2Fa.jp%2Fx%2F&rut=1") == "https://a.jp/x/"
        assert search.unwrap("https://shop.example/") == "https://shop.example/"

    def test_ddg_and_daum_results(self):
        ddg = ('<a rel="nofollow" class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fwww.hotpepper.jp%2FstrJ1%2F">'
               '神楽坂 ルバイヤート</a><a class="result__snippet" href="x">営業時間 17:00～</a>'
               '<a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fwww.youtube.com%2Fwatch">動画</a>')
        got = search.DuckDuckGo(opener=object()).parse(ddg)
        assert got == [{"url": "https://www.hotpepper.jp/strJ1/", "title": "神楽坂 ルバイヤート", "snippet": "営業時間 17:00～"}]

    def test_field_queries_follow_missing_facts(self):
        assert search.field_queries("神楽坂ルバイヤート", "新宿区", "JP", ["opening_hours", "menu"]) == [
            "神楽坂ルバイヤート 新宿区 営業時間", "神楽坂ルバイヤート 新宿区 メニュー"]

    def test_result_page_mentioning_captcha_is_not_blocked(self):
        page = ('<script>var captcha_v2 = 1;</script>'
                '<a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fsokcho-central.co.kr%2F">속초관광수산시장</a>')

        class Response(io.BytesIO):
            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

        class Opener:
            def __init__(self, body):
                self.body = body

            def open(self, request, timeout):
                return Response(self.body.encode())

        assert search.DuckDuckGo(opener=Opener(page), interval=0).search("속초")[1] == "OK"
        blocked = '<form action="//duckduckgo.com/anomaly.js"></form><a href="https://help.example/">help</a>'
        assert search.DuckDuckGo(opener=Opener(blocked), interval=0).search("속초")[1] == "BLOCKED"

    def test_phone_query_is_added(self):
        assert search.queries_for("清水寺", "京都市", "075-551-1234") == ["清水寺 京都市", '"075-551-1234"']

    def test_query_drops_bracketed_aliases(self):
        assert search.query_for("桜本商店Lab.（ラボ）", "姫路市") == "桜本商店Lab. 姫路市"


class TestFetch:
    def test_private_addresses_are_blocked(self):
        with pytest.raises(fetch.BlockedHost):
            fetch.check_public("http://127.0.0.1/admin")
        with pytest.raises(fetch.BlockedHost):
            fetch.check_public("file:///etc/passwd")

    def test_legacy_japanese_encoding(self):
        body = '<meta charset="Shift_JIS"><p>営業時間</p>'.encode("cp932")
        assert "営業時間" in fetch.decode(body, "text/html")

    def test_robots_disallow_is_respected(self):
        class Opener:
            def open(self, request, timeout):
                if request.full_url.endswith("/robots.txt"):
                    return _Resp(b"User-agent: *\nDisallow: /private\n", "text/plain")
                return _Resp(b"<p>ok</p>", "text/html")

        fetcher = fetch.Fetcher(host_interval=0, opener=Opener(), resolve=lambda url: None)
        assert fetcher.fetch("https://example.org/private/a").outcome == "ROBOTS"
        assert fetcher.fetch("https://example.org/open").text == "<p>ok</p>"

    def test_redirect_to_private_address_is_blocked(self):
        class Opener:
            def open(self, request, timeout):
                if request.full_url.endswith("/robots.txt"):
                    raise urllib.error.HTTPError(request.full_url, 404, "x", {}, None)
                raise fetch._Redirect("http://169.254.169.254/latest/meta-data/")

        def resolve(url):
            if "169.254" in url:
                raise fetch.BlockedHost("private")

        fetcher = fetch.Fetcher(host_interval=0, opener=Opener(), resolve=resolve)
        assert fetcher.fetch("https://example.org/a").outcome == "BLOCKED_HOST"

    def test_robots_server_error_means_disallow(self):
        class Opener:
            def open(self, request, timeout):
                raise urllib.error.HTTPError(request.full_url, 503, "x", {}, None)

        fetcher = fetch.Fetcher(host_interval=0, opener=Opener(), resolve=lambda url: None)
        assert fetcher.fetch("https://example.org/a").outcome == "ROBOTS_ERROR"

    def test_compression_bomb_is_cut(self):
        import gzip as gz
        bomb = gz.compress(b"\0" * 5_000_000)
        assert fetch.inflate(bomb, "gzip", 3 * 1024 * 1024) is None
        assert fetch.inflate(gz.compress(b"<p>ok</p>"), "gzip", 1000) == b"<p>ok</p>"

    def test_image_probe_refuses_private_hosts(self):
        def resolve(url):
            raise fetch.BlockedHost("private")
        assert images.probe("http://10.0.0.1/a.jpg", resolve=resolve)[0] == "BROKEN"

    def test_pinned_connection_refuses_mixed_answers(self, monkeypatch):
        def fake(host, port, type=0):
            return [(None, None, None, None, ("93.184.216.34", port)), (None, None, None, None, ("10.0.0.5", port))]
        monkeypatch.setattr(fetch.socket, "getaddrinfo", fake)
        with pytest.raises(fetch.BlockedHost):
            fetch.public_address("rebind.example", 443)

    def test_pinned_connection_connects_to_the_checked_address(self, monkeypatch):
        seen = {}
        monkeypatch.setattr(fetch.socket, "getaddrinfo",
                            lambda host, port, type=0: [(None, None, None, None, ("93.184.216.34", port))])

        def connect(address, timeout=None):
            seen["address"] = address
            raise OSError("stop")
        monkeypatch.setattr(fetch.socket, "create_connection", connect)
        with pytest.raises(OSError):
            fetch._PinnedHTTPConnection("example.org", 80, timeout=1).connect()
        assert seen["address"] == ("93.184.216.34", 80)

    def test_not_modified(self):
        class Opener:
            def open(self, request, timeout):
                if request.full_url.endswith("/robots.txt"):
                    raise urllib.error.HTTPError(request.full_url, 404, "x", {}, None)
                assert request.headers.get("If-none-match") == '"v1"'
                raise urllib.error.HTTPError(request.full_url, 304, "x", {}, None)

        fetcher = fetch.Fetcher(host_interval=0, opener=Opener(), resolve=lambda url: None)
        assert fetcher.fetch("https://example.org/a", etag='"v1"').not_modified


class TestDeadline:
    def test_slow_body_is_cut_at_the_deadline(self):
        class Slow:
            def read(self, n):
                return b"x"

        body, outcome = fetch.read_limited(Slow(), 1000, deadline=0)
        assert outcome == "SLOW"

    def test_truncate_reads_only_the_head(self):
        body, outcome = fetch.read_limited(io.BytesIO(b"x" * 200_000), 65536, deadline=float("inf"), truncate=True)
        assert (len(body), outcome) == (65536, "OK")


class TestRenderRoute:
    class Route:
        def __init__(self, url):
            self.request = type("Req", (), {"url": url, "headers": {"host": "x"}, "post_data_buffer": None,
                                            "method": "GET", "resource_type": "document"})()
            self.result = None

        def abort(self):
            self.result = ("abort",)

        def fulfill(self, status=200, headers=None, body=b""):
            self.result = ("fulfill", status, headers or {})

    def test_images_fonts_and_styles_are_not_fetched_while_rendering(self):
        from pipeline.web import run
        route = self.Route("https://example.jp/a.png")
        route.request.resource_type = "image"
        run._public_only(route)
        assert route.result == ("abort",)

    def test_subrequests_after_the_page_budget_are_aborted(self, monkeypatch):
        from pipeline.web import run
        monkeypatch.setattr(run, "_RENDER_DEADLINE", [0.0])
        route = self.Route("https://cdn.example.jp/app.js")
        run._public_only(route)
        assert route.result == ("abort",)

    def test_private_subrequest_is_aborted(self):
        from pipeline.web import run
        route = self.Route("http://169.254.169.254/latest/meta-data/")
        run._public_only(route)
        assert route.result == ("abort",)

    def test_redirect_is_handed_back_to_the_browser(self, monkeypatch):
        from pipeline.web import run

        class Opener:
            def open(self, request, timeout):
                raise fetch._Redirect("http://10.0.0.1/")
        monkeypatch.setattr(run, "_RENDER_OPENER", Opener())
        monkeypatch.setattr(run, "check_public", lambda url: None)
        route = self.Route("https://example.org/")
        run._public_only(route)
        assert route.result[:2] == ("fulfill", 302) and route.result[2]["location"] == "http://10.0.0.1/"


class TestImagesAndExcerpt:
    def test_png_and_jpeg_dimensions(self):
        png = b"\x89PNG\r\n\x1a\n" + b"\x00\x00\x00\rIHDR" + struct.pack(">II", 1200, 800)
        assert images.dimensions(png) == (1200, 800)
        jpeg = b"\xff\xd8\xff\xe0\x00\x10" + b"J" * 14 + b"\xff\xc0\x00\x11\x08" + struct.pack(">HH", 600, 900)
        assert images.dimensions(jpeg) == (900, 600)

    def test_official_share_image_is_a_preview_with_site_credit(self):
        page = parse('<meta property="og:image" content="/img/top.jpg"><meta property="og:site_name" content="音羽山 清水寺">'
                     '<img src="/logo.png" alt="清水寺"><img src="/a/hondo.jpg" alt="清水寺 本堂" width="800">')
        got = images.from_page(page, "https://www.kiyomizudera.or.jp/", "OFFICIAL", ["清水寺"])
        assert [(c.url, c.usage, c.credit) for c in got] == [
            ("https://www.kiyomizudera.or.jp/img/top.jpg", "PREVIEW", "音羽山 清水寺"),
            ("https://www.kiyomizudera.or.jp/a/hondo.jpg", "CANDIDATE", None)]

    def test_commons_nearby_serves_free_licenses_only(self):
        def fetch_json(params):
            if params.get("list") == "geosearch":
                return {"query": {"geosearch": [{"title": "File:Kiyomizu-dera 2020.jpg"}, {"title": "File:Other.jpg"}]}}
            return {"query": {"pages": [{"imageinfo": [{"thumburl": "https://upload.wikimedia.org/a.jpg", "width": 4000,
                                                        "thumbwidth": 960, "thumbheight": 640,
                                                        "descriptionurl": "https://commons.wikimedia.org/wiki/File:K",
                                                        "extmetadata": {"LicenseShortName": {"value": "CC BY-SA 4.0"},
                                                                        "Artist": {"value": "<a>Someone</a>"}}}]}]}}
        got = images.commons_nearby(34.99, 135.78, ["Kiyomizu-dera"], fetch_json)
        assert [(c.usage, c.license, c.credit, c.width) for c in got] == [("SERVE", "CC BY-SA 4.0", "Someone", 960)]

    def test_excerpt_puts_fact_lines_first(self):
        page = parse("<p>" + "</p><p>".join(f"お知らせ {i}" for i in range(60)) + "</p><p>営業時間 10:00～18:00</p>")
        assert excerpt.excerpt(page).splitlines()[0] == "お知らせ 59"
        assert "営業時間 10:00~18:00" in excerpt.excerpt(page)

    def test_guide_links_stay_on_site(self):
        page = parse('<a href="/access/">アクセス</a><a href="https://other.jp/guide">ご利用案内</a><a href="/news">news</a>')
        assert excerpt.guide_links(page, "https://www.example.jp/") == ["https://www.example.jp/access/"]

    def test_guide_links_follow_each_missing_fact_first(self):
        page = parse('<a href="/info/">ご利用案内</a><a href="/about/">about</a><a href="/menu/">メニュー</a>'
                     '<a href="/gallery/">ギャラリー</a>')
        got = excerpt.guide_links(page, "https://shop.jp/", ["opening_hours", "menu", "images"])
        assert got[:3] == ["https://shop.jp/info/", "https://shop.jp/menu/", "https://shop.jp/gallery/"]


class _Resp(io.BytesIO):
    def __init__(self, body, content_type):
        super().__init__(body)
        self.status = 200
        self.headers = {"Content-Type": content_type}

    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


def test_english_names_come_from_wikidata_labels_and_skip_known_names():
    asked = []

    def fetch_labels(query):
        asked.append(query)
        return [{"item": {"value": "http://www.wikidata.org/entity/Q1"}, "label": {"value": "Otaru Canal"}}]

    targets = [{"id": 1, "wikidata_id": "Q1"}, {"id": 2, "wikidata_id": "Q2", "name_en": "Kept"}, {"id": 3}]
    assert discover.english_names(targets, fetch_labels) == {1: "Otaru Canal"}
    assert "wd:Q1" in asked[0] and "wd:Q2" not in asked[0]


def test_page_outcomes_fit_status_column():
    # web_pages.status는 VARCHAR(16)이라 더 긴 결과 이름은 페이지 저장 자체가 실패한다.
    import pathlib
    import re
    source = (pathlib.Path(fetch.__file__)).read_text(encoding="utf-8")
    outcomes = set(re.findall(r'outcome="([A-Z_]+)"', source))
    assert outcomes and all(len(o) <= 16 for o in outcomes), sorted(outcomes)


class TestOsmTags:
    def test_hours_rules_holidays_and_conditions(self):
        v = facts.osm_hours("Mo-Fr 11:00-14:00,17:00-22:00; Sa 11:00-22:00; Su off; PH off")
        assert v["days"]["mon"] == [[660, 840], [1020, 1320]] and v["days"]["sun"] == [] and "sat" in v["days"]
        assert facts.osm_hours("24/7")["days"]["wed"] == [[0, 1440]]
        assert facts.osm_hours("Mo-Fr 22:00-02:00")["days"]["fri"] == [[1320, 1560]]
        assert facts.osm_hours("Mo,We-Fr 11:00-15:00, Sa-Su 11:00-21:00")["days"]["sun"] == [[660, 1260]]
        assert "tue" not in facts.osm_hours("Mo,We-Fr 11:00-15:00")["days"]
        for conditional in ("Apr-Oct 09:00-17:00", "sunrise-sunset", 'Mo-Fr 09:00-17:00 "予約制"', "PH off", "", None):
            assert facts.osm_hours(conditional) is None

    def test_old_check_date_marks_hours_stale(self):
        from pipeline.web import run
        claims = run.osm_claims("10:00-18:00", "+81 75-551-1234;+81 75-000-0000", "2019-05-01", 2026)
        assert claims[0].value["stale"] is True and claims[1].value == {"number": "+81 75-551-1234"}
        assert "stale" not in run.osm_claims("10:00-18:00", None, "2025-01-01", 2026)[0].value

    def test_matches_same_qid_or_close_same_name_only(self, tmp_path):
        import duckdb
        path = tmp_path / "osm.parquet"
        con = duckdb.connect()
        rows = """VALUES
            ('node', 1, 35.0000, 135.0000, 'Q1', '09:00-17:00', NULL, NULL, MAP {'k': 'v'}, '金閣寺', NULL, NULL, NULL),
            ('node', 2, 35.1000, 135.1000, NULL, '10:00-20:00', '075-111-2222', NULL, MAP {'k': 'v'}, 'カフェ 一',
             NULL, NULL, NULL),
            ('node', 3, 35.2000, 135.2000, NULL, '10:00-20:00', NULL, NULL, MAP {'k': 'v'}, '茶房', NULL, NULL, NULL)"""
        columns = 'osm_type, osm_id, lat, lon, wikidata, opening_hours, phone, "contact:phone", tags, name, name_ja, name_ko, name_en'
        con.execute("CREATE TABLE osm AS SELECT * FROM (" + rows + ") AS t(" + columns + ")")
        for column in ("wikidata", "phone", '"contact:phone"', "name_ja", "name_ko", "name_en"):
            con.execute(f"ALTER TABLE osm ALTER {column} TYPE VARCHAR")
        con.execute(f"COPY osm TO '{path}'")
        targets = [
            {"id": 10, "name": "Kinkaku", "latitude": 35.004, "longitude": 135.0, "wikidata_id": "Q1"},
            {"id": 11, "name": "カフェ一", "latitude": 35.1003, "longitude": 135.1, "phone": "075-111-2222"},
            {"id": 12, "name": "茶房", "latitude": 35.2010, "longitude": 135.2},
        ]
        got = {r[0]: r[5] for r in discover.from_osm_tags(duckdb.connect(), targets, str(path))}
        assert got == {10: "osm_wikidata", 11: "osm_name"}


class TestOfficialSearchApis:
    def test_kakao_and_naver_api_parse_and_need_keys(self, monkeypatch):
        monkeypatch.delenv("KAKAO_REST_API_KEY", raising=False)
        monkeypatch.delenv("NAVER_HUB_CLIENT_ID", raising=False)
        assert not search.KakaoWeb(opener=object()).available() and not search.NaverApi(opener=object()).available()
        kakao = '{"documents": [{"url": "https://sokcho-central.co.kr/", "title": "<b>속초</b>관광수산시장"}]}'
        assert search.KakaoWeb(opener=object()).parse(kakao) == [{"url": "https://sokcho-central.co.kr/",
                                                                 "title": "속초 관광수산시장"}]
        naver = '{"items": [{"link": "https://www.swcf.or.kr/", "title": "수원문화재단"}]}'
        assert search.NaverApi(opener=object()).parse(naver)[0]["url"] == "https://www.swcf.or.kr/"
        assert search.KakaoWeb(opener=object()).parse("not json") == []
        order = countries.get("KR").search["providers"]
        assert order.index("kakao_web") < order.index("ddg") and all(p in search.PROVIDERS for p in order)

    def test_kakao_local_takes_same_name_within_100m_only(self):
        docs = {"documents": [
            {"place_name": "속초관광수산시장 공영주차장", "phone": "033-630-6230", "distance": "40", "id": "2"},
            {"place_name": "속초관광수산시장", "phone": "033-635-8433", "distance": "60", "id": "1"}]}
        target = {"name": "속초관광수산시장", "latitude": 38.2, "longitude": 128.59}
        assert discover.kakao_local(target, lambda url: docs) == ("033-635-8433", "1")
        far = {"documents": [{"place_name": "속초관광수산시장", "phone": "033", "distance": "250", "id": "1"}]}
        assert discover.kakao_local(target, lambda url: far) is None
        assert discover.kakao_local({"name": "x"}, lambda url: docs) is None
        branch = {"documents": [
            {"place_name": "성심당 리틀키친 롯데백화점대전점", "phone": "1", "distance": "30", "id": "9"},
            {"place_name": "두울샤브칼국수 탄방점", "phone": "042-1", "distance": "82", "id": "3"}]}
        assert discover.kakao_local({"name": "두울샤브칼국수", "latitude": 36, "longitude": 127}, lambda u: branch) == ("042-1", "3")
        assert discover.kakao_local({"name": "성심당", "latitude": 36, "longitude": 127}, lambda u: branch) is None


class TestSearchAndSiteLinks:
    def test_address_tokens(self):
        assert match.address_tokens("강원특별자치도 속초시 중앙로147번길 16 (중앙동)") == ({"중앙로", "중앙동"}, {"속초"})
        assert match.address_tokens("京都府京都市東山区祇園町南側570-120") == ({"祇園町南側"}, {"京都市", "東山区"})
        assert match.address_tokens("中央区南15条西5丁目1-1") == ({"南15条西5"}, {"中央区"})

    def test_search_links_need_address_phone_or_postal(self):
        from pipeline.web import run
        page = parse("<title>神楽坂 ルバイヤート | ホットペッパーグルメ</title><p>東京都新宿区神楽坂3-6-28</p>")
        other = parse("<title>神楽坂 ルバイヤート | ホットペッパーグルメ</title><p>大阪府大阪市北区梅田1-1</p>")
        names, address = ["神楽坂ルバイヤート"], "東京都新宿区神楽坂3-6-28"
        hit = match.score(page, names, "REFERENCE", address=address)
        miss = match.score(other, names, "REFERENCE", address=address)
        assert run.link_status(hit, "search:naver", "REFERENCE", False) == "CONFIRMED"
        assert run.link_status(miss, "search:naver", "REFERENCE", False) == "REJECTED"
        assert run.link_status(miss, "site:jalan", "REFERENCE", False) == "REJECTED"
        ward = parse("<title>札幌護国神社 | じゃらんnet</title><p>北海道札幌市中央区南十五条西</p>")
        same_ward = match.score(ward, ["札幌護国神社"], "REFERENCE", address="中央区")
        assert run.link_status(same_ward, "site:jalan", "REFERENCE", False) == "CONFIRMED"
        assert run.link_status(same_ward, "search:naver", "REFERENCE", False) == "REJECTED"
        assert run.link_status(miss, "search:naver", "OFFICIAL", False, distinctive=True) == "CONFIRMED"
        assert run.link_status(miss, "search:naver", "OFFICIAL", False, distinctive=False) == "REJECTED"
        assert not run.distinctive_name(["なぎさ"]) and run.distinctive_name(["神楽坂ルバイヤート"])
        assert match.address_tokens("美瑛町丸山2丁目5-21") == ({"丸山"}, {"美瑛町"})
        assert match.address_tokens("2-11 Kaminoboricho") == ({"kaminoboricho"}, set())
        assert run.link_status(miss, "overture", "OFFICIAL", False) == "CONFIRMED"

    def test_listing_site_area_links_match_catalog_names(self):
        from pipeline.web import sites
        site = sites.SITES["jalan"]
        page = parse('<a href="//www.jalan.net/kankou/spt_13104ah2140016473/">新宿御苑</a>'
                     '<a href="//www.jalan.net/kankou/spt_13104ah2140016473/kuchikomi/">2,689件</a>'
                     '<a href="//www.jalan.net/kankou/spt_13104ag2130009655/">花園神社</a>')
        spots = sites.list_links(page, "https://www.jalan.net/kankou/cit_131040000/", site)
        assert spots == [("新宿御苑", "https://www.jalan.net/kankou/spt_13104ah2140016473/"),
                         ("花園神社", "https://www.jalan.net/kankou/spt_13104ag2130009655/")]
        places = [(1, sites.name_keys("新宿御苑")), (2, sites.name_keys("新宿中央公園"))]
        assert sites.match_area(spots, places) == [(1, "https://www.jalan.net/kankou/spt_13104ah2140016473/")]


def test_area_names_near_coordinates_give_region_evidence():
    from pipeline.web import geohint
    areas = geohint.AreaNames([(34.46, 133.99, ("直島町", "Naoshima")), (34.34, 134.04, "高松市"), (35.69, 139.70, "新宿区")])
    assert areas.near(34.458, 133.995) == ["直島町", "Naoshima", "高松市"]
    assert areas.near(None, None) == []
    page = parse("<title>直島コーヒー</title><p>香川県香川郡直島町3922</p>")
    plain = match.score(page, ["直島コーヒー"], "OFFICIAL", address="3922-50")
    hinted = match.score(page, ["直島コーヒー"], "OFFICIAL", address="3922-50", region_hints=["直島町"])
    assert "+region" not in plain.basis and "+region" in hinted.basis
    heritage = parse("<title>보물 수원 방화수류정 | 국가유산포털</title>")
    assert "+region" in match.score(heritage, ["방화수류정"], "TOURISM", address="수원천로392번길 44-6",
                                    region_hints=["수원시"]).basis


def test_listing_subpages_must_stay_under_the_shop_path():
    from pipeline.web import run
    base = "https://www.hotpepper.jp/strJ000125412/"
    assert run.under_path(base, "https://www.hotpepper.jp/strJ000125412/food/")
    assert not run.under_path(base, "https://www.hotpepper.jp/strJ000999999/")
    assert not run.under_path("https://food3.korea724.info/kr/a-shop.html", "https://food3.korea724.info/kr/other-shop.html")
    assert not run.under_path("https://site.kr/", "https://site.kr/about")
    assert run.under_path("https://site.kr/", "https://site.kr/")


def test_wikivoyage_hours_and_price_become_reference_facts():
    from pipeline.web import run
    got = {c.field: c.value for c in run.wikivoyage_claims("Daily 09:00-17:00 (last entry 16:30)", "¥1200", "2025-07-12", "JP", 2026)}
    assert got["opening_hours"]["days"]["mon"] == [[540, 1020]] and got["admission_fee"]["amount"] == 1200
    old = run.wikivoyage_claims("10:00-18:00", "Adult ₩4,000; child ₩2,000", "2015-10-13", "KR", 2026)
    assert all(c.value.get("stale") for c in old) and old[1].value["amount"] == 4000
    assert run.wikivoyage_claims(None, "一般{{JPY|510}}、大学生{{JPY|250}}", None, "JP", 2026)[0].value["amount"] == 510
    assert run.wikivoyage_claims(None, "¥500-1000", None, "JP", 2026) == []


def test_wikipedia_lead_images_keep_free_photos_only():
    def fetch(params, api=None):
        if params.get("prop") == "pageimages":
            return {"query": {"pages": [{"title": "藤前干潟", "pageimage": "Fujimae-higata.jpg"},
                                        {"title": "俵美術館", "pageimage": "Map_of_Hyogo_Prefecture_Ja.svg"}]}}
        return {"query": {"pages": [{"title": "File:Fujimae-higata.jpg", "imageinfo": [{
            "thumburl": "https://upload.wikimedia.org/a/960px-Fujimae.jpg", "width": 2000, "thumbwidth": 960,
            "descriptionurl": "https://commons.wikimedia.org/wiki/File:Fujimae-higata.jpg",
            "extmetadata": {"LicenseShortName": {"value": "CC BY-SA 4.0"}, "Artist": {"value": "<a>Someone</a>"}}}]}]}}
    got = images.wikipedia_lead_images({1: "藤前干潟", 2: "俵美術館"}, "ja", fetch)
    assert list(got) == [1] and got[1].usage == "SERVE" and got[1].license == "CC BY-SA 4.0" and got[1].credit == "Someone"


def test_result_page_providers_need_robots_permission():
    class Store:
        def cached_search(self, provider, query):
            return None
    allowed = {"https://html.duckduckgo.com/html/?q=q"}
    class ResultPage(search.Provider):
        name, base = "result_page", "https://search.example/?q="

    router = search.Router(Store(), "KR", budget=_FreeBudget(), providers=[ResultPage(opener=object()), search.DuckDuckGo(opener=object()),
                                                     search.KakaoWeb(opener=object())],
                           robots=lambda url: url in allowed)
    assert [p.name for p in router.providers] == ["ddg", "kakao_web"] and router.disallowed == ["result_page"]


def test_snapshots_without_source_refs_still_read_phones(tmp_path):
    import duckdb
    con = duckdb.connect()
    assert discover.from_snapshots(con, [], None, None) == []
    assert discover.phones_from_snapshots(con, None, None) == []


def test_pages_are_interleaved_by_host_capped_and_junk_hosts_skipped():
    from pipeline.web import run
    due = [(1, "https://a.kr/1"), (2, "https://a.kr/2"), (3, "https://a.kr/3"), (4, "https://b.kr/1"), (5, "https://junk.kr/1")]
    pages, skipped, deferred = run.schedule_pages(due, {"junk.kr"}, 2)
    assert [p[0] for p in pages] == [1, 4, 2] and [r[0] for r in skipped] == [5] and deferred == 1
    tourism = [(i, f"https://www.visitjeju.net/kr/detail/{i}") for i in range(4)] + [(9, "https://shop.kr/")]
    kinds = hosts.HostKinds(url_hosts=[], web_hosts=[("visitjeju.net", "tourism")])
    pages, _, deferred = run.schedule_pages(tourism, set(), 2, kinds)
    assert pages[0][0] == 0 and len(pages) == 5 and deferred == 0


class TestSharedCallBudget:
    class Redis:
        """eval 스크립트 대신 같은 규칙(모든 창이 남아 있을 때만 모두 올린다)을 흉내 낸다."""
        def __init__(self):
            self.counts = {}

        def eval(self, script, n, *args):
            keys, limits = args[:n], [int(x) for x in args[n:n + 3]]
            for i, (k, limit) in enumerate(zip(keys, limits)):
                if limit > 0 and self.counts.get(k, 0) >= limit:
                    return [i + 1, self.counts[k]]
            for k, limit in zip(keys, limits):
                if limit > 0:
                    self.counts[k] = self.counts.get(k, 0) + 1
            return [0]

        def get(self, key):
            return self.counts.get(key)

    def test_one_counter_for_every_country_using_the_key(self):
        from pipeline.web import budget
        shared = self.Redis()
        apis = {"kakao_web": {"budget_id": "kakao-search-web", "daily": 3, "zone": "Asia/Seoul"}}
        kr, jp = budget.CallBudget(apis, shared, now=lambda: 1_800_000_000), budget.CallBudget(apis, shared, now=lambda: 1_800_000_000)
        assert [kr.take("kakao_web"), jp.take("kakao_web"), kr.take("kakao_web"), jp.take("kakao_web")] == [True, True, True, False]
        assert kr.used_today("kakao_web") == 3 and kr.take("unlisted")
        assert kr.keys("kakao-search-web", "Asia/Seoul")[1].startswith("route:budget:{kakao-search-web}:d:")

    def test_counter_errors_stop_calls(self):
        from pipeline.web import budget

        class Down:
            def eval(self, *a):
                raise ConnectionError("valkey down")
        assert not budget.CallBudget({"kakao_web": {"budget_id": "k", "daily": 10}}, Down()).take("kakao_web")


def test_municipal_open_data_rows_become_official_facts():
    from pipeline.web import opendata
    assert opendata.available_days("水以外") == [0, 1, 3, 4, 5, 6] and opendata.available_days("土日") == [5, 6]
    row = {"名称": "はえばる観光案内所", "緯度": "26.187401", "経度": "127.73033", "利用可能曜日": "水以外", "開始時間": "10:00",
           "終了時間": "16:00", "料金（基本）": "無料", "連絡先電話番号": "(098)882-6776"}
    got = {c.field: c.value for c in opendata.row_claims(row, "JP")}
    assert got["opening_hours"]["days"]["mon"] == [[600, 960]] and got["opening_hours"]["days"]["wed"] == []
    assert got["admission_fee"]["free"] and got["phone"]["number"] == "(098)882-6776"
    places = [(7, ["はえばる観光案内所"], 26.1875, 127.7304), (8, ["はえばる観光案内所"], 26.30, 127.80)]
    assert [p for p, _ in opendata.match([row], places)] == [7]


def test_commas_alone_are_not_prices():
    lines = ["아빠의 눈빛을 보니,,,,,,맘에 드신듯 하네요", "그것도 주문,,,,,", "메뉴 ,,, 원"]
    assert facts._menu(lines, "KR") is None and facts._fee(lines, "KR") is None and facts._price_range(lines, "KR") is None


def test_very_long_urls_are_dropped():
    assert hosts.canonical("https://blog.example.kr/" + "%EA%B0%80" * 900) is None
    assert hosts.canonical("https://blog.example.kr/a") == "https://blog.example.kr/a"


def test_redirect_target_robots_is_respected():
    class Opener:
        def __init__(self):
            self.calls = []

        def open(self, request, timeout):
            self.calls.append(request.full_url)
            if request.full_url.endswith("/robots.txt"):
                body = b"User-agent: *\nDisallow: /private/" if "b.example" in request.full_url else b""
                return _Resp(body, "text/plain")
            raise fetch._Redirect("https://b.example/private/page")

    opener = Opener()
    f = fetch.Fetcher(host_interval=0, opener=opener, resolve=lambda u: None)
    r = f.fetch("https://a.example/x")
    assert r.outcome == "ROBOTS" and "https://b.example/private/page" not in opener.calls


def test_browser_launch_failure_keeps_the_fetched_page(monkeypatch):
    from pipeline.web import run
    result = run.PageResult(1, "https://a.jp/", fetch.Response("https://a.jp/", "https://a.jp/", 200))

    def broken(items, fetcher, stats, emit):
        raise TimeoutError("BrowserType.launch: Timeout 180000ms exceeded")
    monkeypatch.setattr(run, "_render_pages", broken)
    out = []
    run._render_stream([result], None, Counter(), out.append, log=lambda m: None)
    assert out == [result] and not result.rendered and "browser" in result.response.error


class TestHostQueue:
    def test_one_page_per_host_at_a_time_and_busiest_host_first(self):
        from pipeline.web import run
        pages = [(1, "https://a.kr/1"), (2, "https://a.kr/2"), (3, "https://a.kr/3"), (4, "https://b.kr/1")]
        q = run.HostQueue(pages, lambda host: 0.0)
        first, second = q.take(), q.take()
        assert first[0] == "a.kr" and second[0] == "b.kr"
        q.done("b.kr")
        q.done("a.kr")
        assert q.take()[1][0] == 2

    def test_host_that_keeps_refusing_is_left_for_the_next_run(self):
        from pipeline.web import run
        pages = [(i, f"https://deny.kr/{i}") for i in range(8)] + [(9, "https://ok.kr/1")]
        q = run.HostQueue(pages, lambda host: 0.0, refusal_streak=3)
        seen = []
        while (item := q.take()) is not None:
            seen.append(item[1][0])
            q.done(item[0], refused=item[0] == "deny.kr")
        assert 9 in seen and len([i for i in seen if i != 9]) == 3 and q.dropped == 5

    def test_waits_for_the_host_slot_instead_of_handing_out_a_busy_host(self):
        import threading
        import time
        from pipeline.web import run
        slot = {"a.kr": 0.0}
        q = run.HostQueue([(1, "https://a.kr/1"), (2, "https://a.kr/2")], lambda host: slot[host])
        host, _ = q.take()
        got = []
        t = threading.Thread(target=lambda: got.append(q.take()))
        t.start()
        time.sleep(0.05)
        assert not got
        slot["a.kr"] = time.monotonic() + 0.05
        q.done(host)
        t.join(1)
        assert got[0][1][0] == 2 and q.waits >= 1
        q.done("a.kr")
        assert q.take() is None


def test_page_that_matches_no_place_does_not_fetch_subpages():
    from pipeline.web import run

    class OnePage:
        def __init__(self):
            self.urls = []

        def fetch(self, url, etag=None, last_modified=None):
            self.urls.append(url)
            body = ("<html><title>다른 가게</title><body>" + "안내 " * 150 +
                    '<a href="/info">이용안내 영업시간</a></body></html>')
            return fetch.Response(url, url, 200, "text/html", body.encode(), text=body)

    fetcher = OnePage()
    t = {"id": 1, "name": "성산일출봉", "address": "제주 서귀포시 성산읍 일출로 284-12", "phone": None}
    result = run._fetch_page_unsafe(fetcher, 9, "https://other.kr/", None, None, [(t, "OFFICIAL", "search:kakao_web")])
    assert result.judged[0][4] != "CONFIRMED" and fetcher.urls == ["https://other.kr/"] and not result.subpages


def test_ads_and_analytics_are_not_fetched_while_rendering():
    from pipeline.web import run
    assert run._is_tracker("https://www.googletagmanager.com/gtag/js?id=x")
    assert run._is_tracker("https://t1.daumcdn.net/kas/static/ba.min.js")
    assert not run._is_tracker("https://t1.daumcdn.net/cfile/tistory/abc.jpg")
    assert not run._is_tracker("https://cdn.example.jp/app.js")


def test_refusing_host_is_asked_again_only_after_retry_after():
    import time
    f = fetch.Fetcher(host_interval=0.0)
    f._back_off("deny.jp", "120")
    assert f.next_slot("deny.jp") - time.monotonic() > 100
    f._back_off("slow.jp", None)
    assert 20 < f.next_slot("slow.jp") - time.monotonic() <= fetch.REFUSAL_BACKOFF_SECONDS
    f._back_off("huge.jp", "99999")
    assert f.next_slot("huge.jp") - time.monotonic() <= fetch.MAX_BACKOFF_SECONDS


def test_links_with_spaces_or_local_script_paths_are_requested_percent_encoded():
    from pipeline.web.fetch import request_url
    assert request_url("https://a.jp/guide/fee list.html ") == "https://a.jp/guide/fee%20list.html"
    assert request_url("https://a.jp/ご利用案内.html?q=料金") == \
        "https://a.jp/%E3%81%94%E5%88%A9%E7%94%A8%E6%A1%88%E5%86%85.html?q=%E6%96%99%E9%87%91"
    assert request_url("https://a.jp/a%20b.html") == "https://a.jp/a%20b.html"


def test_source_homepage_value_that_is_not_a_host_is_dropped():
    from pipeline.web.hosts import canonical
    assert canonical("영업시간 문의는 전화로 " * 20) is None
    assert canonical("www.example.jp") == "http://www.example.jp/"


def test_image_values_outside_column_ranges_are_dropped():
    from pipeline.web.store import _int4
    assert _int4(2**31) is None and _int4(-1) is None and _int4(1200) == 1200 and _int4(None) is None


def test_robots_that_could_not_be_read_blocks_instead_of_allowing_everything():
    from pipeline.web.fetch import BACKING_OFF, Fetcher, Response
    for response in (Response("r", "r", 200, error="응답이 기한 안에 끝나지 않았다", outcome="FAILED"),
                     Response("r", "r", 429, error=BACKING_OFF, outcome="HTTP_ERROR"),
                     Response("r", "r", 429, error="HTTP 429", outcome="HTTP_ERROR")):
        fetcher = Fetcher()
        fetcher._get = lambda *a, r=response, **k: r
        assert not fetcher.allowed("https://x.example/menu")
        assert fetcher.robots_unavailable("https://x.example/menu")
    fetcher = Fetcher()
    fetcher._get = lambda *a, **k: Response("r", "r", 404, error="HTTP 404", outcome="HTTP_ERROR")
    assert fetcher.allowed("https://x.example/menu")


@pytest.mark.parametrize(("role","country","line","field","value"), [
    ("SIGHT","KR","권장 관람시간: 약 1시간 30분","visit_duration",{"min_minutes":90,"max_minutes":90}),
    ("SIGHT","JP","見学時間の目安：45〜60分","visit_duration",{"min_minutes":45,"max_minutes":60}),
    ("SIGHT","TW","建議停留時間：1小時20分鐘","visit_duration",{"min_minutes":80,"max_minutes":80}),
    ("LODGING","TW","入住時間：15:00–22:00","check_in",{"opens":900,"latest_arrival":1320}),
    ("LODGING","JP","チェックイン24h","check_in",{"all_day":True}),
    ("LODGING","KR","소요시간: 30분","visit_duration",None),
    ("LODGING","JP","チェックイン｜フロント 24時間","check_in",None),
    ("SIGHT","KR","서울역 출발 소요시간: 30분","visit_duration",None),
])
def test_visit_duration_and_check_in_are_role_and_scope_specific(role, country, line, field, value):
    got = {fact.field:fact.value for fact in facts.extract(parse(f"<p>{line}</p>"), country, role)}
    assert got.get(field) == value


def test_depicted_photos_require_license_and_name_and_dedupe_bursts():
    def photo(stem, license_name="CC BY 4.0"):
        return {"title": f"File:{stem}.jpg", "imageinfo": [{
            "thumburl": f"https://upload.wikimedia.org/{stem}.jpg", "thumbwidth": 960,
            "descriptionurl": f"https://commons.wikimedia.org/wiki/File:{stem}.jpg",
            "extmetadata": {"LicenseShortName": {"value": license_name}, "Artist": {"value": "author"}}}]}

    def api(params):
        assert params["gsrsearch"] == "haswbstatement:P180=Q42"
        return {"query": {"pages": [photo("Market-12345"), photo("Market-12346"), photo("Other"),
                                     photo("Market night", "CC BY-NC 4.0"), photo("Market_logo")]}}
    result = images.commons_depicts("Q42", ["Market"], api)
    assert [(c.match_basis, c.credit) for c in result] == [("depicts:Q42", "author")]
    assert not images.commons_depicts("Q42 OR Q5", ["Market"], api)
    assert images.photo_key("https://upload.wikimedia.org/wikipedia/commons/a/ab/A.jpg") == images.photo_key(
        "https://thumb.wikimedia.org/wikipedia/commons/thumb/a/ab/A.jpg/960px-A.jpg")


def test_probe_requires_valid_raster_and_no_credentials():
    class Fake:
        def open(self, *args, **kwargs):
            res = io.BytesIO(b"<html>not a photo</html>")
            res.headers = {"Content-Type": "image/jpeg"}
            return res

    assert images.probe("https://x.invalid/a", Fake(), lambda _: None)[0] == "NOT_IMAGE"
    assert images.probe("https://user@x.invalid/a", Fake(), lambda _: None)[0] == "BROKEN"
