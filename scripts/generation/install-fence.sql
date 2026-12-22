-- 모든 쓰기와 작업자를 소진한 뒤 읽기 전용 전환 구간에서 한 번만 설치한다.
BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '25s';
LOCK TABLE public.itineraries IN SHARE ROW EXCLUSIVE MODE;
UPDATE public.generation_window SET epoch=gen_random_uuid(), mode='CLOSED' WHERE singleton;
CREATE TRIGGER generation_writer_fence BEFORE INSERT ON public.itineraries
    FOR EACH ROW EXECUTE FUNCTION public.generation_require_writer();
CREATE CONSTRAINT TRIGGER generation_commit_fence
    AFTER INSERT ON public.itineraries DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION public.generation_require_commit();
COMMIT;
