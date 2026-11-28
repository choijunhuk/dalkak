# 딸깍 마켓 설계 (M4)

작성 2026-11-28, 같은 날 독립 검토를 반영해 고침. 상위 설계서 `2026-11-25-dalkak-design.md` 9절(마켓)과 10절(요금과 보상)을 구체화한다. 백엔드는 Supabase(사용자 결정, 2026-11-28).

## 1. 목적과 완료 기준

사용자가 만든 매크로를 올리고, 다른 사람이 검사된 매크로를 설치하고, 제작자가 새 버전을 올리면 설치한 사람이 업데이트를 받는다. 목록은 다운로드 수가 아니라 7일 유지 설치 수로 정렬한다.

완료 기준(상위 설계서 11절 M4): 올리기 → 검사 → 설치 → 업데이트가 실제 Supabase 프로젝트와 에뮬레이터 두 대(제작자, 설치자)에서 끝까지 동작한다.

범위 밖(M4에서 하지 않음): 요금·광고·포인트 분배(M5), 유지 설치 조작에 대한 강한 방어(M5, 5절), 관리자 화면(Supabase Studio로 대신), webhook 트리거(M4b, 8절), 댓글·별점, "고친 매크로" 감지와 fork 표시 꾸밈(M4b).

## 2. 실패 조건

다음 중 하나라도 일어나면 마켓은 실패다.

- 올린 매크로에 `secret: true` 변수의 값이 남아 서버에 저장된다. (헤더·본문에 직접 쓴 값은 완전히 막을 수 없다. 4절의 경고·거부로 줄이고 한계를 화면과 문서에 적는다.)
- 설치 화면이 보여 준 권한·위험도·외부 전송 주소와 실제로 설치되는 매크로가 다르다.
- 권한이나 위험도가 늘어난 업데이트가 사용자 확인 없이 적용된다.
- 검수 대기 중인 버전이 설치자에게 내려간다.
- 다른 사람의 매크로·버전·설치 기록을 고치거나 지울 수 있다.
- 차단된 매크로가 **온라인인 기기에서** 다음 동기화 뒤에도 계속 실행된다. (오래 오프라인인 기기는 막을 수 없다. 대신 동기화가 7일 넘게 실패하면 마켓에서 받은 위험도 `high` 매크로를 끄고 알린다.)

## 3. 접근

**클라이언트는 새 라이브러리 없이 REST로 붙는다.** Supabase는 DB(PostgREST), 인증(GoTrue), 서버 함수(Edge Functions)를 모두 HTTP로 연다. 앱은 이미 `HttpURLConnection` 기반 HTTP 코드를 갖고 있다. `supabase-kt`는 Ktor와 직렬화 라이브러리를 끌고 와 의존성 규칙과 맞지 않는다.

**계정**: 둘러보기와 설치는 익명 로그인. 올리기와 신고는 이메일 OTP로 연결한 계정(익명 계정에 이메일을 붙이면 같은 id가 유지된다). 익명 로그인에는 캡차(Cloudflare Turnstile)를 켠다(Supabase 권고). 이메일 OTP를 실제 사용자에게 보내려면 사용자 지정 SMTP가 필요하다(기본 메일은 팀원에게만, 시간당 2통). Google 로그인은 나중에.

**보안 경계는 설치하는 기기의 엔진이다.** 서버 함수(Deno)는 엔진(Kotlin)을 돌릴 수 없고, YAML 파서도 다르다(중복 키, 불리언 표기, 별칭 처리). 그래서:
- 엔진에 순수 함수 `MarketFacts.derive(doc)`를 둔다: 권한(설정했거나 기본값이 있는 매개변수의 권한, 레지스트리 규칙 그대로), 위험도(최댓값), 외부 전송 도메인, 사용한 유형 id, 빌드 변형 요구(`full` 전용 유형), `call` 사용 여부, 정적으로 풀 수 없는 주소 여부.
- 설치 화면은 **기기가 도출한 값**을 보여 준다. 서버가 저장한 값과 하나라도 다르면 설치를 막고 신고를 권한다(fail-closed).
- 서버 함수는 같은 규칙의 TypeScript 구현으로 목록 표시값과 검수 판정을 만든다. 엔진 쪽에서 YAML 말뭉치와 기대 출력(골든 파일)과 `registry.json`을 빌드 때 내보내고, 서버 테스트가 그것을 그대로 읽어 일치를 확인한다.

**공유 매크로의 제한(M4)**: `call` 금지(설치자 기기의 다른 매크로를 부르면 설치 화면과 실제 동작이 달라지고, 로컬 id가 바뀌면 참조도 깨진다). `webhook` 트리거 금지(M4b 전에는 동작하지 않음). 정적으로 풀 수 없는 외부 주소(`trigger.*`, `save_as` 결과, `var.set`이 바꾸는 변수가 들어간 URL)는 "동적 주소"로 표시하고 위험도를 `high`로 올려 검수로 보낸다.

## 4. 검사 규칙 (기기와 서버 공통, 서버는 추가로 크기·속도 제한)

1. 크기 256 KiB 이하, 별칭 수와 별칭 확장 크기 제한(엔진과 같은 4배 규칙). 서버는 파싱 전에 크기와 `&`·`*` 개수로 먼저 거른다(서버 함수 CPU 2초 제한, 별칭 폭탄 방지).
2. 최상위 키와 `dalkak` 버전, YAML 안의 `id`·`version`이 요청의 `slug`·`version`과 같음.
3. `secret: true` 변수에 `default`가 남아 있으면 거부(기기는 올리기 전에 `MacroWriter.writeForShare`로 지움).
4. 헤더 이름이 `Authorization`, `Proxy-Authorization`, `Cookie`, `X-Api-Key`이거나 `token`·`secret`·`key`·`password`를 포함하는데 값이 비밀 변수 참조가 아닌 리터럴이면 거부. URL 쿼리의 같은 이름도. 본문의 긴 무작위 문자열은 올리기 화면에서 경고.
5. 유형 id가 레지스트리에 있음, `call`·`webhook` 없음.
6. 도메인 도출: `http.request`의 `url`, `url.open`의 `url`. 템플릿은 `vars.<이름>`의 기본값만 정적으로 풀고, 그 변수를 `var.set`이 바꾸면 동적. 정규화: 스킴 소문자, 사용자 정보(`a@b`) 제거 후 호스트, 호스트 소문자, IDN은 punycode, 끝의 점 제거. 리다이렉트는 따라가지 않으므로 표시 도메인이 첫 요청 대상이다(앱의 HTTP 처리기가 리다이렉트를 따르는지 확인하고, 따른다면 끔).
7. 위험도: 사용한 정의의 최댓값. 동적 주소가 있으면 `high`.

## 5. 데이터 모델 (Postgres, 모든 표에 RLS)

클라이언트 역할(`anon`, `authenticated`)에는 아래 표의 쓰기 권한을 주지 않는다. 쓰기는 서버 함수(서비스 역할)로만 하고, 각 함수가 호출자 JWT, 소유자, 상태, `is_anonymous` 클레임을 직접 확인한다(익명 사용자도 `authenticated` 역할이다).

| 표 | 내용 | 읽기 |
|---|---|---|
| `profiles` | `id`(=auth uid), `handle`(고유), `is_admin`, `created_at` | `handle` 공개 |
| `macros` | `id`, `owner`, `slug`(고유), `title`, `summary`, `published_version`, `pending_version`, `status`(`published`·`pending_review`·`hidden`·`blocked`), `block_reason`, `forked_from`, `variant`(`any`·`full`), `retained_installs`(집계 캐시), `created_at`, `updated_at` | `published_version`이 있고 `hidden`·`blocked`가 아닌 것은 공개, 그 외는 소유자·관리자 |
| `macro_versions` | `macro_id`, `version`, `yaml`, `yaml_sha256`, `facts`(jsonb: 권한·위험도·도메인·유형·변형), `registry_version`, `min_app_version`, `changelog`, `review`(`auto`·`pending`·`approved`·`rejected`), `created_at` — **UPDATE·DELETE 금지 트리거**(불변) | 공개 버전이거나 소유자·관리자 |
| `installs` | `id`, `macro_id`, `user_id`(`on delete set null`), `device_hash`, `version`, `installed_at`, `last_enabled_at`, `enabled_days`, `removed_at`, 원자료(`was_anonymous`, `account_created_at`, `ip_prefix_hash`) | 본인 |
| `reports` | `macro_id`, `reporter`, `reason`, `created_at` (매크로당 사람당 1건, 그 매크로를 설치한 적 있는 이메일 연결 계정만) | 관리자 |

## 6. 흐름

**올리기** (이메일 연결 계정, 시간당 10회)
1. 기기: 엔진 검증, 4절 검사, `writeForShare`. 화면에 기기 도출 값을 보여 주고 확인받는다.
2. 서버 함수 `publish`: 4절 검사를 다시 하고, 새 매크로면 `macros` 행을 만들고, 기존 매크로면 소유자·`blocked` 아님·버전 증가를 확인한다. `forked_from`은 호출자가 그 원본을 설치한 기록이 있을 때만 받는다.
3. 위험도 `high`면 버전 `review = pending`, `macros.pending_version`만 갱신(공개 버전은 그대로). 아니면 `review = auto`, `published_version` 갱신. 관리자가 Studio에서 승인하면 `published_version`으로 옮긴다.

**둘러보기**: 공개된 것만, `retained_installs` 내림차순. Play 빌드는 `variant = full`을 숨긴다. 검색은 제목·요약 부분 일치(PostgREST 필터 값은 이스케이프).

**설치** (익명 가능, 사용자당 분당 10회·하루 50회)
1. 기기: 공개 버전의 YAML을 받아 `yaml_sha256`을 확인하고, 엔진 파서·검증기·`derive`를 돌린다. 하나라도 실패하거나 서버 `facts`와 다르면 설치하지 않는다. 앱의 레지스트리 버전이 `min_app_version`보다 낮으면 "앱을 업데이트해 주세요".
2. 설치 화면: 하는 일을 레지스트리 문장으로 풀어 보여 주고(언제/조건/실행), 권한·위험도·외부 전송 도메인(동적 주소는 그렇다고)·YAML 원문 보기.
3. 저장: 로컬 매크로 id가 겹치면 저장 직전 한 곳에서만 바꾼다. 마켓 연결 정보(마켓 id, 원본 id, 버전, 설치 id, 받은 원문 해시)는 `files/market/<macroId>.json`(매크로 내용이 아니라 출처 정보). 비밀 변수는 비어 있으므로 "값을 넣어 주세요" 안내.
4. 서버 함수 `install`이 `installs` 행을 만든다.

**동기화**(`heartbeat`, 설치당 하루 2회까지, 실패하면 다음 날 재시도): 앱이 하루 한 번(기존 알람 장치) 마켓 출처 매크로마다 설치 id, 켜짐 여부, 오늘 실행 횟수, 지웠는지를 보낸다. 서버는 켜져 있으면 `last_enabled_at`·`enabled_days`를, 지웠으면 `removed_at`을 갱신하고, 각 매크로의 `published_version`, `status`, `block_reason`을 돌려준다. 앱은 마지막 성공 시각을 기록하고 7일 넘게 실패하면 2절대로 처리한다.

**업데이트**: `published_version`이 기기의 연결 정보 버전보다 크면 "업데이트" 표시. 업데이트 화면은 변경 내용과 **기기가 도출한** 권한·위험도·도메인 차이를 보여 주고, 사용자가 눌러야 적용한다(M4는 자동 적용 없음). 늘어난 항목은 강조한다. 설치 뒤 로컬에서 고쳤다면 원문 해시가 달라지므로 "고친 내용이 사라진다"고 경고한다.

**신고와 차단**: 신고 5건(5절의 신고 자격)이면 `hidden`(목록에서 빠짐, 설치된 기기는 계속 동작, 관리자가 되돌릴 수 있음). 관리자가 `blocked`로 바꾸면 다음 동기화에서 기기가 그 매크로를 끄고 사유를 보여 준다(다시 켤 수 없음, 지울 수는 있음).

**계정 삭제**: 앱 설정에서 계정과 올린 매크로를 지울 수 있다(서버 함수 `delete_account`). 설치 기록은 `user_id`만 비워 집계 원자료로 남는다.

## 7. 유지 설치 수

**유지 설치** = 설치 후 7일이 지났고, 그 기간 켜져 있던 날이 5일 이상이며(`enabled_days`), 7일째 이후에도 켜짐 보고가 있고, 소유자 본인이 아닌 설치. 같은 매크로에서 `device_hash`당 1회. 하루 한 번 `pg_cron`으로 `macros.retained_installs`를 다시 계산한다(언제든 원자료에서 재계산 가능).

**M4에서는 조작을 막지 못한다.** 익명 계정을 계속 만들거나, 앱 데이터를 지워 `device_hash`를 바꾸거나, REST를 직접 호출하면 부풀릴 수 있다. 그래서 M4의 유지 설치 수는 **목록 정렬에만 쓰고 돈이나 슬롯과 연결하지 않는다.** M4에서 하는 것은 비용을 올리고 나중에 걸러낼 수 있게 하는 것까지다: 캡차, 사용자·IP 접두당 설치 상한, 원자료 보관(`was_anonymous`, 계정 생성 시각, IP 접두 해시, 켜진 날 수, 실행 횟수). 기기 증명(Play Integrity, `full` 판은 따로 정책), 급증 탐지, 분배 보류는 보상 분배를 시작하는 M5에서 한다.

익명 계정은 Supabase가 자동으로 지우지 않으므로 30일 동안 활동이 없고 설치가 없는 익명 계정을 지우는 정리 작업을 둔다.

## 8. webhook (M4b)

외부 서비스가 URL로 이벤트를 보내면 기기의 매크로가 실행되는 트리거. 앱이 꺼져 있을 때 깨우려면 FCM(Firebase 의존성) 또는 기기가 상시 연결을 유지하는 방법(배터리 부담)이 필요하다. M4a가 끝난 뒤 따로 정한다.

## 9. 플랫폼 조건 (2026-11 확인)

- 무료 플랜: 프로젝트 2개, DB 500MB, 월 활성 사용자 5만, 서버 함수 월 50만 회, 7일 활동이 없으면 일시 정지(정지 중에는 동기화·차단이 멈춤), 자동 백업 없음. **실사용자를 받기 전에 Pro(월 25달러)로 바꾼다.**
- 서버 함수: CPU 2초, 메모리 256MB(https://supabase.com/docs/guides/functions/limits).
- 익명 로그인: IP당 시간당 30회 기본 한도, 캡차 권고, 자동 정리 없음(https://supabase.com/docs/guides/auth/auth-anonymous).
- 이메일: 기본 SMTP는 팀원에게만, 시간당 2통(https://supabase.com/docs/guides/auth/auth-smtp).
- `pg_cron`: Supabase Cron으로 SQL에서 만든다(https://supabase.com/docs/guides/cron). 무료 플랜에서 되는지는 M4a-1 첫 마이그레이션에서 확인한다.

## 10. 구현 순서

| 조각 | 내용 | 확인 |
|---|---|---|
| M4a-0 | 엔진: `MarketFacts.derive`, 4절 검사 중 기기 쪽, 골든 말뭉치와 `registry.json` 내보내기 태스크. 앱 HTTP 처리기의 리다이렉트 확인 | 엔진 테스트, 민감 경로라 두 모델 리뷰 |
| M4a-1 | `server/`: 마이그레이션(표, RLS, 불변 트리거, 집계·정리 함수, `pg_cron`), 서버 함수 `publish`·`install`·`heartbeat`·`report`·`delete_account`, 골든 일치 테스트, 로컬 `config.toml`(익명 로그인, 캡차 자리, 속도 제한)과 호스팅 설정 체크리스트 | Supabase CLI 로컬 스택(Docker 필요): RLS로 남의 행 쓰기 거부, 익명 계정의 올리기 거부, 비밀 값·리터럴 인증 헤더·`call` 거부, 검수 대기 버전이 동기화에 안 나옴, 버전 행 수정 거부 |
| M4a-2 | 앱: 익명 계정, 둘러보기·설치(기기 도출과 서버 값 비교, 원문 해시), 마켓 연결 정보 파일, 동기화와 차단 반영, 7일 실패 처리 | 로컬 스택 + 에뮬레이터 |
| M4a-3 | 앱: 이메일 OTP 연결, 올리기, 업데이트, 신고, 계정 삭제 | 로컬 스택(로컬 메일함) + 에뮬레이터 두 대 |
| M4a-4 | 실제 Supabase 프로젝트에 배포, 호스팅 설정, 완료 기준 확인 | 실제 프로젝트 + 에뮬레이터 두 대 |

## 11. 사용자 결정이 필요한 것

- 로컬 테스트용 Docker 실행(M4a-1부터).
- 실제 Supabase 프로젝트 생성(M4a-4 전, 개발용을 일찍 만들어도 됨): 프로젝트 URL과 `anon` 키를 앱 빌드 설정에, `service_role` 키는 서버 함수 비밀 값으로.
- 이메일 OTP용 SMTP 서비스(M4a-4 전).
- 캡차(Cloudflare Turnstile) 계정(M4a-4 전).
- 실사용자 전 Pro 전환 시점.
- 마켓 이용 약관과 개인정보 처리방침(공개 전).
