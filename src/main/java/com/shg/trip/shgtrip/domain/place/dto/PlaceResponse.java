package com.shg.trip.shgtrip.domain.place.dto;

import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.web.WebFacts;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

public record PlaceResponse(
        Long id,
        String name,
        String address,
        BigDecimal latitude,
        BigDecimal longitude,
        String category,
        String description,
        BigDecimal rating,
        Integer priceLevel,
        String openingHours,
        String imageUrl,
        String region,
        OffsetDateTime savedAt,
        String nameKo,
        /** 사진 작성자·라이선스·원본 페이지. 표시 의무가 없는 사진(TourAPI)은 null이다. */
        String imageCredit,
        String imageLicense,
        String imageSourceUrl,
        /** 영업시간이 관광공사 원문·장소 공식 사이트·관광기관 페이지에서 왔는지. 아니면 화면이 미확인으로 보인다. */
        boolean hoursConfirmed,
        /** 장소 공식 홈페이지·전화. 확인되지 않았으면 null이다. */
        String websiteUrl,
        String phone,
        /** 대표 사진 말고 보여 줄 사진. 상세 조회만 채우고 목록·검색은 비어 있다. */
        List<Image> images,
        /** 입장료·마지막 입장·휴무·예약·식사 가격과 출처. 상세 조회만 채운다 */
        PlaceFactsResponse facts
) {
    /** credit·license·sourceUrl은 사진 아래 출처 표시에 그대로 쓴다. */
    public record Image(String url, String credit, String license, String sourceUrl) {}

    public PlaceResponse {
        images = images == null ? List.of() : List.copyOf(images);
    }

    public PlaceResponse(Long id, String name, String address, BigDecimal latitude, BigDecimal longitude,
                         String category, String description, BigDecimal rating, Integer priceLevel,
                         String openingHours, String imageUrl, String region, OffsetDateTime savedAt, String nameKo,
                         String imageCredit, String imageLicense, String imageSourceUrl, boolean hoursConfirmed,
                         String websiteUrl, String phone) {
        this(id, name, address, latitude, longitude, category, description, rating, priceLevel, openingHours, imageUrl,
                region, savedAt, nameKo, imageCredit, imageLicense, imageSourceUrl, hoursConfirmed, websiteUrl, phone,
                List.of(), null);
    }

    public PlaceResponse withImages(List<Image> shown) {
        return new PlaceResponse(id, name, address, latitude, longitude, category, description, rating, priceLevel,
                openingHours, imageUrl, region, savedAt, nameKo, imageCredit, imageLicense, imageSourceUrl,
                hoursConfirmed, websiteUrl, phone, shown, facts);
    }

    public PlaceResponse withFacts(PlaceFactsResponse placeFacts) {
        return new PlaceResponse(id, name, address, latitude, longitude, category, description, rating, priceLevel,
                openingHours, imageUrl, region, savedAt, nameKo, imageCredit, imageLicense, imageSourceUrl,
                hoursConfirmed, websiteUrl, phone, images, placeFacts);
    }

    public PlaceResponse withVisitFacts(VisitFacts visit) {
        VisitFacts.Status status = visit.weeklyHoursStatus(openingHours);
        if (status == null) return withFacts(PlaceFactsResponse.of(visit));
        String hours = visit.regularHours(openingHours);
        return new PlaceResponse(id, name, address, latitude, longitude, category, description, rating, priceLevel,
                hours, imageUrl, region, savedAt, nameKo, imageCredit, imageLicense, imageSourceUrl,
                hours != null && status == VisitFacts.Status.CONFIRMED,
                websiteUrl, phone, images, PlaceFactsResponse.of(visit));
    }

    /** 휴관 시설·비방문 건물은 확인된 이름과 주소만으로 찾아볼 수 있다. */
    public static PlaceResponse nameListing(Place place, String category, String notice) {
        return new PlaceResponse(place.getId(), place.getName(), place.getAddress(), null, null, category,
                notice, null, null, null, null, place.getRegion(), place.getSavedAt(), null,
                null, null, null, false, null, null);
    }

    public static PlaceResponse from(Place place) {
        return new PlaceResponse(
                place.getId(),
                place.getName(),
                place.getAddress(),
                place.getLatitude(),
                place.getLongitude(),
                place.getCategory(),
                place.getDescription(),
                place.getRating(),
                place.getPriceLevel(),
                place.getOpeningHours(),
                place.getImageUrl(),
                place.getRegion(),
                place.getSavedAt(),
                place.getNameKo(),
                place.getImageCredit(),
                place.getImageLicense(),
                place.getImageSourceUrl(),
                WebFacts.CONFIRMED_HOURS_SOURCES.contains(String.valueOf(place.getOpeningHoursSource()))
                        && place.getOpeningHours() != null,
                place.getWebsiteUrl(),
                place.getPhone()
        );
    }
}
