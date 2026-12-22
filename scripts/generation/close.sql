-- 이미 발급된 권한도 폐기한다. 진행 중 저장과는 generation_window 행에서 직렬화한다.
BEGIN;
SET LOCAL lock_timeout = '5s';
UPDATE public.generation_window SET epoch=gen_random_uuid(), mode='CLOSED' WHERE singleton;
COMMIT;
