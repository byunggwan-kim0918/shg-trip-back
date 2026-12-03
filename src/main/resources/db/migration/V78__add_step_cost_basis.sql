SET LOCAL lock_timeout = '5s';

ALTER TABLE itinerary_steps ADD COLUMN cost_basis VARCHAR(12);
ALTER TABLE alternative_options ADD COLUMN cost_basis VARCHAR(12);

COMMENT ON COLUMN itinerary_steps.cost_basis IS '장소 비용 근거: CONFIRMED(공식·관광기관 금액)·ESTIMATED(참고 출처·메뉴·기본값)·UNKNOWN(금액 모름, estimated_cost 비움). 근거를 기록하기 전 일정은 NULL.';
COMMENT ON COLUMN alternative_options.cost_basis IS 'itinerary_steps.cost_basis와 같은 값. 대안을 고르면 스텝으로 옮긴다.';
