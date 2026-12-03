package com.shg.trip.shgtrip.domain.itinerary.dto;

import com.shg.trip.shgtrip.domain.place.dto.PlaceFactsResponse;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.web.WebFacts;

import java.math.BigDecimal;

public record PlaceResponse(
        Long id,
        String name,
        String address,
        BigDecimal latitude,
        BigDecimal longitude,
        String category,
        String region,
        String country,
        BigDecimal rating,
        Integer priceLevel,
        String openingHours,
        String imageUrl,
        String description,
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
        /** 입장료·마지막 입장·휴무·예약·식사 가격과 그 출처. 사실이 없으면 null이다. */
        PlaceFactsResponse facts
) {
    public static PlaceResponse from(Place place) {
        return from(place, null);
    }

    public static PlaceResponse from(Place place, VisitFacts facts) {
        if (place == null) return null;
        String openingHours = facts == null ? place.getOpeningHours() : facts.regularHours(place.getOpeningHours());
        VisitFacts.Status status = facts == null ? null : facts.weeklyHoursStatus(place.getOpeningHours());
        boolean confirmed = status != null ? status == VisitFacts.Status.CONFIRMED
                : WebFacts.CONFIRMED_HOURS_SOURCES.contains(String.valueOf(place.getOpeningHoursSource()));
        return new PlaceResponse(
                place.getId(), place.getName(), place.getAddress(),
                place.getLatitude(), place.getLongitude(),
                place.getCategory(), place.getRegion(), place.getCountry(),
                place.getRating(), place.getPriceLevel(),
                openingHours, place.getImageUrl(),
                place.getDescription(), place.getNameKo(),
                place.getImageCredit(), place.getImageLicense(), place.getImageSourceUrl(),
                confirmed && openingHours != null,
                place.getWebsiteUrl(), place.getPhone(),
                PlaceFactsResponse.of(facts)
        );
    }
}
