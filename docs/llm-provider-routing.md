# LLM 공급자·모델 경로

생성형 LLM 호출은 모두 `global/llm`을 거친다. 호출부는 작업 목적(`LlmTask`)과 고정 지침·동적 입력·응답 형식만 정하고, 어느 공급자·모델로 갈지는 `application.yml`의 `llm.routing`이 정한다. 임베딩(`text-embedding-3-small`, 768차원)은 이 경로와 따로 `OpenAIEmbeddingService`가 부른다.

## 구조

| 층 | 클래스 | 맡는 일 |
|---|---|---|
| 호출부 | `EnrichCallGenerator`, `DraftCallGenerator`, `AssemblyCallGenerator`, `StoryGenerationService`, `TripChatInterpreter`, `DestinationRecommender`, `PromotedPlaceEnricher`, `BatchEnrichScheduler`, `PlaceLinkJob` | 프롬프트·응답 형식, 응답 값 검사 |
| 경로 | `LlmRoutes`, `LlmRoutingProperties` | 작업 → 공급자·모델·effort·출력 상한·시간 제한·시도 횟수·캐시 보관 시간. 기동할 때 한 번 검증 |
| 공통 실행 | `LlmGateway`(실시간), `LlmBatchClient`(Batch) | 꺼진 공급자 차단, 재시도, 비용 기록(`LlmUsageMeter`), 지표(`llm.calls`·`llm.tokens`·`llm.call.duration`). 다른 공급자·모델로 넘기는 대체 호출은 없다 |
| 공급자 어댑터 | `openai/OpenAIResponsesAdapter`·`OpenAIBatchAdapter`, `anthropic/AnthropicMessagesAdapter`·`AnthropicBatchAdapter` | 요청 변환, 인증, 구조화 출력, 오류 분류, 사용량 변환 |

## 기본 경로

| 작업(`llm.routing.tasks.*`) | 모델 | effort | 시도 | 환경변수 |
|---|---|---|---|---|
| enrich-input | gpt-6-luna | none | 3 | `LLM_MODEL_ENRICH_INPUT` |
| draft-itinerary | gpt-6.2-sol | low | 3 | `LLM_MODEL_DRAFT` |
| edit-itinerary | gpt-6.2-sol | low | 3 | `LLM_MODEL_EDIT` |
| trip-story | gpt-6-luna | none | 3 | `LLM_MODEL_STORY` |
| trip-chat-turn | gpt-6-luna | none | 2(시간 초과도 재시도), 시한 80초 | `LLM_MODEL_CHAT` |
| destination-recommend | gpt-6-luna | none | 1 | `LLM_MODEL_CHAT` |
| place-enrich | gpt-6-luna | none | 1, 시한 90초 | `LLM_MODEL_PLACE_ENRICH` |
| place-enrich-batch | gpt-6-luna | none | Batch | `LLM_MODEL_PLACE_ENRICH` |
| place-link-batch | gpt-6-luna | none | Batch | `LLM_MODEL_PLACE_ENRICH` |

`LLM_ENABLED_PROVIDERS` 기본값은 `openai`다. 모델 목록(`llm.routing.models`)에 없는 모델, 모델이 받지 않는 effort(Sol의 none 등), 꺼진 공급자의 모델로 가는 경로가 하나라도 있으면 기동하지 않는다. gpt-6.1-terra는 비교 후보로 목록에만 있고, gpt-6.2-astra는 목록에 없어 쓸 수 없다. 시한(`max-total`)을 둔 작업은 시간 제한 × 시도 횟수 + 재시도 대기(최대 20초씩)가 시한을 넘어도 기동하지 않는다. 대화 해석은 대화 대기 상한, 실시간 보강은 한 차례 점유 시한(2분) 안에 끝나야 해서 둔다. 점이 든 모델 id는 yml에서 `"[gpt-6.2-sol]"`처럼 대괄호로 감싸야 키가 쪼개지지 않는다.

## 바꾸는 방법

- 모델: 해당 `LLM_MODEL_*`를 바꿔 다시 배포한다. 실행 중에는 바뀌지 않고, 진행 중인 생성·배치는 시작할 때 고른 경로로 끝난다.
- 캐시 범위: OpenAI 요청은 `prompt_cache_options.mode=explicit`로 보내고 고정 지침(developer 메시지) 끝에만 캐시 지점을 둔다. 기본(implicit) 모드는 user 메시지 끝까지 써서 요청마다 다른 입력에 쓰기 단가(입력의 1.25배)를 물린다. 고정 지침이 1,024토큰보다 짧으면 캐시되지 않고 일반 입력 단가로 낸다.
- 12시간 캐시: `llm.routing.tasks.<작업>.cache-ttl: 12h`. 쓰기 단가가 30분의 두 배라 같은 지침이 12시간 안에 여러 번 읽히는 작업만 켠다.
- Anthropic을 다시 쓸 때: `LLM_ENABLED_PROVIDERS=openai,anthropic`, `ANTHROPIC_API_KEY`, 그리고 옮길 작업의 `LLM_MODEL_*`을 `claude-*`로 함께 바꾼다. 공급자만 켜면 경로는 OpenAI 그대로다.

## 비용 기록

- 응답 사용량은 일반 입력·캐시 읽기·캐시 쓰기(12시간 몫 따로)·출력으로 나눠 센다. 추론 토큰은 출력에 들어 있어 따로 더하지 않는다.
- 실패 응답에 사용량이 실려 오면 그 값을 센다.
- 공급자가 사용량을 주지 않은 응답과 시간 초과·응답 유실처럼 결과를 모르는 호출은 입력 글자 수와 출력 상한으로 추정해 센다.
- 단가는 `LlmBudgetProperties` 한 곳에 있고 Batch는 그 절반(`batchPriceOf`)이다. 배치 보강 견적(`EnrichEstimate`)과 `place-pipeline/pipeline/llm_budget.py`도 같은 값을 쓴다.
- 로그 `LLM 호출 task=… provider=… model=… prompt=…`의 prompt는 고정 지침의 SHA-256 앞 12자리다. 생성 기록(`generation_traces.models`)에도 작업별 경로와 프롬프트 지문이 남는다.

## 실패 종류

`LlmException.Kind`로 나눈다. 429·5xx·연결 실패는 경로 시도 횟수 안에서 다시 보내고, 시간 초과는 `retry-timeouts`를 켠 작업만 다시 보낸다. 400·422는 요청 탓(장소 보강은 장소 실패 횟수에 센다), 404는 모델·주소 설정 문제라 장소 탓으로 세지 않는다. 잔액 소진(`insufficient_quota`)·인증 오류는 다시 보내지 않는다.

## Batch

- 새 제출은 작업 경로의 공급자로만 간다. 결과를 다시 받을 때(`BATCH_ENRICH_RESUME_BATCH_ID`)는 배치 id 접두어(`batch_` OpenAI, `msgbatch_` Anthropic)로 공급자를 찾고, 꺼진 공급자의 배치는 조회하지 않는다.
- OpenAI 결과는 결과 파일과 오류 파일을 모두 받아 `custom_id`로 장소를 찾는다. 만료·취소·일시 오류는 실패 횟수에 세지 않고 다음 실행에서 다시 묻고, 요청 오류(400·404·422)만 센다.
- Anthropic에 남은 배치 결과를 회수하려면 그 공급자를 켜는 설정 변경이 필요하다. 승인 없이 켜지 않는다.
