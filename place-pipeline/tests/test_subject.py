"""페이지 주체 판정. 라벨 표본에서 고른 정상·오연결 제목을 고정한다."""
import pytest

from pipeline.web import subject
from pipeline.web.parse import Page


def verdict(title, name, role="SIGHT", address=None, lines=(), phone=None, names=None):
    place = {"place_role": role, "address": address, "phone": phone}
    return subject.check(Page(title=title, lines=list(lines)), place, names or [name])[0]


@pytest.mark.parametrize("title,name,role", [
    ("동래시장공영주차장 주차요금·운영시간·주차대수 | 주차장 검색기", "동래시장", "MARKET"),
    ("속초관광수산시장(중앙시장) 근처 명한의원 오시는 길·주차·진료시간", "속초관광수산시장", "MARKET"),
    ("2026 부산국제록페스티벌 총정리｜10월 2~4일 삼락생태공원", "삼락생태공원", "SIGHT"),
    ("춘천 감자탕 돈까스 맛집 충렬탑 원조 뼈다귀 감자탕 솔직후기 : 네이버 블로그", "충렬탑(강원)", "SIGHT"),
    ("箱根 芦ノ湖 成川美術館 | 箱根ナビ箱根ナビ", "芦ノ湖", "SIGHT"),
    ("野方店｜24時間営業のフィットネス ジム｜エニタイムフィットネス・中野区", "中野区", "SIGHT"),
    ("秋のヨコアリくんまつり2023 | 横浜アリーナ", "横浜アリーナ", "ACTIVITY"),
    ("[경기도 양평군] 머무름", "택승정", "SIGHT"),
])
def test_page_about_another_subject_is_not_this_place(title, name, role):
    assert verdict(title, name, role) != "OK"


@pytest.mark.parametrize("title,name,role", [
    ("[신대방삼거리 맛집] 시래불고기 화풍정 - 담백건강한 시래기 주먹불고기", "시래불고기 화풍정", "MEAL"),
    ("採用情報 | 新国立劇場", "新国立劇場", "ACTIVITY"),
    ("부산맛집 - 부산 기장 THE EAST IN BUSAN 일등가 오리불고기 :) : 네이버 블로그", "일등가", "MEAL"),
    ("서울 타이완 게스트하우스 | 서울특별시 중구 숙박 체크인·주차·주변 맛집 - 축제가자", "서울 타이완 게스트하우스", "LODGING"),
    ("부산 서구 송도 해상 케이블카 이용 후기. 주차 정보.", "부산 송도해상케이블카", "ACTIVITY"),
    ("황제잠수함 서면본점", "황제잠수함", "MEAL"),
    ("춘천 의암공원 (강원 춘천시 삼천동) 시설 및 공연 장소 정보 소리114", "의암공원", "SIGHT"),
    ("芦ノ湖スカイライン ドライブ情報", "芦ノ湖スカイライン", "SIGHT"),
    ("富士山 ライブカメラ", "富士山", "SIGHT"),
    ("서울대학교 대학원 안내", "서울대학교", "SIGHT"),
    ("스타벅스 강남R점 - 매장 정보", "스타벅스 강남R점", "CAFE"),
    ("리움미술관 | 관람 안내", "리움", "SIGHT"),
    ("箱根彫刻の森美術館 | 公式", "箱根 彫刻の森", "SIGHT"),
    ("진해군항제 축제 일정 안내", "진해군항제 축제", "ACTIVITY"),
    ("경주월드 - 카페", "경주월드", "ACTIVITY"),
    ("롯데월드 | 호텔 패키지", "롯데월드", "ACTIVITY"),
    ("K-POP 스퀘어 관람 코스 안내", "K-POP 스퀘어", "SIGHT"),
    ("Bus Stop 3 Cafe", "Bus Stop 3 Cafe", "CAFE"),
])
def test_page_about_this_place_is_kept(title, name, role):
    assert verdict(title, name, role) == "OK"


def test_list_of_places_is_a_multi_page():
    assert verdict("여름 휴가철 만족도 높은 강원도 계곡 TOP 20 추천 베스트", "막동계곡") == "MULTI"
    assert verdict("運河にレトロな街並み！小樽で外せない、おすすめ観光スポット25選", "小樽運河") == "MULTI"


def test_name_missing_from_title_needs_phone_or_postal_code():
    title = "관광지·명소(상세) | 무장애 관광정보"
    assert verdict(title, "해동용궁사") == "OTHER"
    assert verdict(title, "해동용궁사", phone="051-722-7744", lines=["문의 051-722-7744"]) == "OK"


def test_head_office_footer_is_not_the_place_address():
    lines = ["부산 기장군 해동용궁사 가는 길", "본사 서울특별시 강남구 테헤란로 1"]
    assert verdict("해동용궁사 안내", "해동용궁사", address="부산광역시 기장군 기장읍 용궁길 86", lines=lines) == "OK"


def test_page_confirmed_for_places_in_different_regions_keeps_only_the_named_one():
    linked = [(1, ["동문시장"], "jeju"), (2, ["서문시장"], "daegu"), (3, ["중앙시장"], None)]
    assert subject.shared_outliers("동문시장 장보기 안내", linked) == {2, 3}
    assert subject.shared_outliers("동문시장 장보기 안내", [(1, ["동문시장"], "jeju"), (2, ["서문시장"], None)]) == set()


def test_address_in_another_city_is_a_different_place():
    lines = ["주소 충청북도 진천군 문진로 1026"]
    assert verdict("문수암", "문수암", address="경상남도 고성군 상리면 무선리", lines=lines) == "REGION"
    assert verdict("문수암", "문수암", address="충청북도 진천군 진천읍 금사로 252", lines=lines) == "OK"
