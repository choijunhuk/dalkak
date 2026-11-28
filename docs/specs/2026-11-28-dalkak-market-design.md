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

**공유 매크로의 제한(M4)**: `call` 금지(설치자 기기의 다른 매크로를 부르면 설치 화면과 실제 동작이 달라지고, 로컬 id가 바뀌면 참조도 깨진다). `webhook` 트리거 금지(M4b 전에는 동작하지 않음). `macro.enable`·`macro.disable` 금지(`call`과 같은 이유: 설치자 기기의 다른 매크로를 건드림). 정적으로 풀 수 없는 외부 주소(`trigger.*`, `save_as` 결과, `var.set`이 바꾸는 변수가 들어간 URL)는 "동적 주소"로 표시하고 위험도를 `high`로 올려 검수로 보낸다. 정적으로 읽었어도 호스트를 뽑지 못하는 주소(공백, `https:host`, `%` 인코딩 호스트, 숫자 IPv4 변형 등)도 동적 주소로 본다(fail-closed). 사설·루프백 주소(설치자의 내부망을 가리키는 주소)는 공유 거부(`PRIVATE_ADDRESS`)이므로 올릴 수 없고, 설치 화면에 사설로 보인 주소가 허용되는 경우는 없다. 앱의 HTTP 처리기는 **마켓에서 설치한 매크로**(연결 정보가 있는 매크로, 읽지 못한 연결 정보 파일도 포함)에 한해 같은 `normalize`가 호스트를 뽑지 못하는 URL과 실행 때 정해진 호스트가 사설·루프백 리터럴(`192.168.0.1`, `localhost`, `127.0.0.1` 등)인 URL을 거부하고, 연결 직전에 DNS로 풀어 호스트가 루프백·링크 로컬·사이트 로컬·any-local·멀티캐스트·ULA·CGNAT 주소로 풀리면 거부한다. 그래서 화면에 보인 곳과 실제 요청 대상이 갈리지 않는다. 사용자 본인 매크로(복제본 포함)는 예전처럼 보낸다. 출시 빌드는 `https://` 마켓 주소만 쓴다(`http://`이면 빌드가 실패하고, 앱도 "연결 안 됨"으로 본다). DNS 리바인딩(확인과 연결 사이에 답이 바뀜)은 막지 못한다.

## 4. 검사 규칙 (기기와 서버 공통, 서버는 추가로 크기·속도 제한)

1. 크기 256 KiB 이하, 별칭 수와 별칭 확장 크기 제한(엔진과 같은 4배 규칙). 서버는 파싱 전에 크기와 `&`·`*` 개수로 먼저 거른다(서버 함수 CPU 2초 제한, 별칭 폭탄 방지).
2. 최상위 키와 `dalkak` 버전, YAML 안의 `id`·`version`이 요청의 `slug`·`version`과 같음.
3. `secret: true` 변수에 `default`가 남아 있으면 거부(기기는 올리기 전에 `MacroWriter.writeForShare`로 지움). 크기(1번)는 이 공유본의 UTF-8 바이트로 잰다.
4. 인증값 규칙(`TOO_LARGE` 외 이슈 코드는 `MarketIssueCode`).
   - 이름: 헤더 이름이 `Authorization`, `Proxy-Authorization`, `Cookie`이거나 `token`·`secret`·`key`·`password`를 포함(소문자 비교, `X-Api-Key`는 `key`로 걸림). URL 쿼리 키도 같다. 쿼리 키가 템플릿이면 정적으로 풀어(6번의 변수 기본값 규칙) 풀린 텍스트를 퍼센트 디코딩한 뒤 이름 규칙을 적용하고, 풀 수 없거나 디코딩이 깨진 키는 인증 이름으로 본다(fail-closed).
   - 값(비어 있지 않은 것만): `{{vars.<비밀 변수>}}` 하나, 또는 고정 접두 `Bearer ` / `Basic `(대소문자 구분, 하나만) 바로 뒤에 그 참조 하나이고 다른 글자가 없을 때만 통과. 리터럴과 섞이거나 참조가 둘이면 `CREDENTIAL_HEADER`(경로 `do[i].headers.<이름>`) 또는 `CREDENTIAL_QUERY`(경로 `do[i].url`).
   - `headers`가 맵이 아니라 템플릿 하나(`"{{vars.h}}"`)면 검사가 안을 볼 수 없으므로 `HEADERS_NOT_LITERAL`(`do[i].headers`). `body`는 문자열 템플릿이 정상 용도이므로 제한하지 않는다.
   - `http.request`의 헤더 이름이 양끝의 U+0020 이하 문자를 뗀 뒤 ASCII 소문자로 `host`이면 `HOST_HEADER`(경로 `do[i].headers.<쓴 그대로의 이름>`).
   - 비밀 변수에 쓰는 `var.set`(이름이 비밀 변수이거나, 이름이 템플릿인데 비밀 변수가 하나라도 있음)의 `value`는 `{{vars.<비밀 변수>}}` 또는 `{{trigger.…}}` 참조 하나뿐이어야 하며 아니면 `SECRET_LITERAL_SET`(`do[i].value`). 글자가 섞이거나 다른 변수·`save_as` 결과·리터럴이면 이슈.
   - 본문의 긴 무작위 문자열은 올리기 화면에서 경고.
5. 유형 id가 레지스트리에 있음(`UNKNOWN_TYPE`), `call`(`USES_CALL`)·`webhook`(`USES_WEBHOOK`)·`macro.enable`·`macro.disable`(`USES_MACRO_CONTROL`, 경로 `do[i]`) 없음.
6. 도메인 도출: `http.request`의 `url`, `url.open`의 `url`(문자열이 아니거나 읽을 수 없으면 동적).
   - 정적 풀이: 템플릿은 `{{vars.<이름>}}`의 기본값만 쓴다. 변수가 선언됐고, 비밀이 아니고, 기본값이 문자열(안에 `{{`가 없음)·정수·불리언이며, 어떤 `var.set`도 쓰지 않을 때만 값이 정해진다(`var.set`의 이름이 템플릿이면 모든 변수가 바뀔 수 있다고 본다). 정수는 10진 정수 표기. 실수 기본값, 템플릿이 든 기본값, 그 밖의 참조(`trigger.*`, `save_as` 결과, 필드)는 읽을 수 없다. 템플릿이 파싱되지 않아도 읽을 수 없다.
   - 위치 규칙: 첫 `{{` 앞의 리터럴이 `스킴://호스트[:포트]`와 그 권한의 끝(`/`, `?`, `#` 중 하나)까지 갖추고, 권한 끝 앞까지가 정규화되면 그 뒤의 모든 참조(비밀 변수, `trigger.*`, `save_as`, 변수 기본값을 `var.set`이 바꾸는 경우 포함)는 호스트를 바꿀 수 없으므로 도메인은 정적이다. 참조가 권한 안이나 그 앞에 있으면(`https://{{x}}/`, `https://h{{x}}`, `https://h:{{x}}/`, `{{vars.base}}/x`) 위 정적 풀이로 전체를 풀어 보고, 풀리지 않으면 동적.
   - 읽을 수 있는 텍스트가 정규화에 실패하면(`MarketDomains.normalize`가 null) 동적 주소로 `dynamicUrls`에 넣고(위험도 `high`) 이슈 `URL_NOT_HTTP`(`do[i].url`)도 낸다. 풀 수 없어서 동적인 주소에는 `URL_NOT_HTTP`가 없다.
   - 정규화 `MarketDomains.normalize`: 스킴 소문자(`http`·`https`만, 뒤에 `//`), 공백·제어문자·역슬래시가 있으면 null, 사용자 정보(`a@b`, `@`는 하나까지) 제거 후 호스트, 포트는 숫자만 있어야 하며 버림, 호스트 소문자, IDN은 punycode, 끝의 점 하나 제거, 레이블은 `[a-z0-9_-]+`. `ß`·`ς`·ZWJ/ZWNJ·`。`(U+3002, U+FF0E, U+FF61)가 든 호스트는 null(IDNA2003과 UTS46이 다르게 읽음). 마지막 레이블이 숫자뿐이거나 `0x`로 시작하면 점 4개의 10진수 IPv4(각 0~255, 앞자리 0 없음)만 통과하고 나머지(`2130706433`, `0x7f.0.0.1`, `127.1`, `0177.0.0.1`)는 null. IPv6는 대괄호 안 RFC 5952 정규형(소문자, 가장 긴 0 묶음(길이 2 이상, 같으면 앞쪽)을 `::`로, 앞자리 0 제거), 점이 든 꼬리와 IPv4 매핑(`::ffff:0:0/96`)은 null.
   - 사설·루프백 호스트는 도메인에 그대로 넣고 이슈 `PRIVATE_ADDRESS`(`do[i].url`)를 내며 위험도를 `high`로 한다. 대상: `localhost`, `*.local`, IPv4 `0/8`·`127/8`·`10/8`·`172.16/12`·`192.168/16`·`169.254/16`, IPv6 `::`·`::1`·`fc00::/7`·`fe80::/10`.
   - 리다이렉트는 따라가지 않으므로(앱의 HTTP 처리기는 `instanceFollowRedirects = false`) 표시 도메인이 첫 요청 대상이다.
7. 위험도: 사용한 정의의 최댓값. 동적 주소나 사설·루프백 도메인이 있으면 `high`.
8. 도출·검사 결과의 모양(서버 이식용).
   - `typeIds`는 트리거·조건·액션의 유형 id만 담고 제어 단계(`if`, `repeat`, `call`, `stop`)는 담지 않는다(`call`은 `usesCall`). 중복 없이 정렬한다.
   - 모든 목록(`typeIds`, `domains`, `permissions`, `dynamicUrls`)의 정렬은 코드 단위(UTF-16) 문자열 비교다. `dynamicUrls`는 `path`, 같으면 `typeId` 순이고, `path`는 `do[2]`, `do[0].then[1]`, `do[0].else[0]`, `do[1].do[0]`(repeat), `on_error[0]`처럼 쓴다. 문자열 비교이므로 `do[10]`은 `do[2]` 앞에 온다.
   - 이슈 순서: 크기, `vars`(선언 순서), `when`, `if`, `do`(단계 순서, 중첩은 `then`, `else`, `do` 순으로 깊이 우선), `on_error`. 한 단계 안에서는 유형 없음, `macro.*`, 비밀 `var.set`, `headers` 템플릿, Host 헤더(헤더 맵 순서), 인증 헤더(맵 순서)와 쿼리, `URL_NOT_HTTP`, `PRIVATE_ADDRESS` 순이다. 같은 코드·경로는 한 번만 낸다(처음 것을 남김).
   - 숫자 포트는 정수 표기만 읽는다(`8443`). 정수 기본값을 템플릿으로 넣을 때는 10진 정수로 쓰고, 실수 기본값은 읽지 않으므로 포트 자리의 실수는 동적이다.

## 5. 데이터 모델 (Postgres, 모든 표에 RLS)

클라이언트 역할(`anon`, `authenticated`)에는 아래 표의 쓰기 권한을 주지 않는다. 쓰기는 서버 함수(서비스 역할)로만 하고, 각 함수가 호출자 JWT, 소유자, 상태, `is_anonymous` 클레임을 직접 확인한다(익명 사용자도 `authenticated` 역할이다).

| 표 | 내용 | 읽기 |
|---|---|---|
| `profiles` | `id`(=auth uid), `handle`(고유), `is_admin`, `created_at` | `handle` 공개 |
| `macros` | `id`, `owner`(`on delete set null`: 계정 삭제는 행을 지우지 않는다), `slug`(고유, 삭제 뒤에도 점유), `title`, `summary`, `published_version`, `pending_version`, `status`(`published`·`pending_review`·`hidden`·`blocked`·`withdrawn`), `block_reason`, `forked_from`, `variant`(`any`·`full`), `retained_installs`(집계 캐시), `created_at`, `updated_at` | `published_version`이 있고 `hidden`·`blocked`·`withdrawn`이 아닌 것은 공개, 그 외는 소유자·관리자. 클라이언트는 열 단위로만 읽는다(`id, slug, title, summary, published_version, status, variant, retained_installs, created_at, updated_at, forked_from`). `owner`·`pending_version`·`block_reason`은 숨기고, 소유자는 `my_macros()`(`SECURITY DEFINER`, 자기 행만)로 전체 행을 본다 |
| `macro_versions` | `macro_id`, `version`, `yaml`, `yaml_sha256`, `facts`(jsonb: 권한·위험도·도메인·유형·변형), `registry_version`, `min_app_version`, `changelog`, `review`(`auto`·`pending`·`approved`·`rejected`), `created_at` — **UPDATE·DELETE 금지 트리거**(불변. 예외 둘: `review`가 `pending`에서 `approved`·`rejected`로 바뀌는 것(승인이 곧 그 변경이다, 다른 열은 그대로여야 함), 매크로가 이미 지워진 뒤 함께 지워지는 것, 계정 삭제 함수가 `withdrawn`으로 바꾼 매크로의 버전을 지우는 것(트랜잭션 로컬 설정으로 그 함수 안에서만 통과)) | 공개 버전이거나 소유자·관리자 |
| `installs` | `id`, `macro_id`, `user_id`(`on delete set null`), `device_hash`, `version`, `installed_at`, `last_enabled_at`, `enabled_days`, `removed_at`, 원자료(`was_anonymous`, `account_created_at`, `ip_prefix_hash`). 계정이 없어진 행(`user_id` null)은 `install`의 `previous_install_id`로 같은 기기(`device_hash`)·같은 매크로의 새 계정에 옮겨진다(6절) | 본인 |
| `reports` | `macro_id`, `reporter`, `reason`, `created_at` (매크로당 사람당 1건, 그 매크로를 설치한 적 있는 이메일 연결 계정만) | 관리자 |

## 6. 흐름

**올리기** (이메일 연결 계정, 시간당 10회)
1. 기기: `writeForShare`로 공유 텍스트를 만들고(비밀 변수 값이 지워진다), 그 텍스트를 다시 읽어 엔진 검증, 4절 검사, `derive`를 돌린다(4절 3번이 비밀 기본값을 거부하므로 지우기가 검사보다 먼저다). 화면에 기기 도출 값을 보여 주고 확인받는다. 이메일 코드의 "틀림"과 "만료"는 인증 서버가 구분해 주지 않아(`otp_expired` 하나) 앱은 한 문구로 안내한다.
2. 서버 함수 `publish`: 4절 검사를 다시 하고, 새 매크로면 `macros` 행을 만들고, 기존 매크로면 소유자·`blocked` 아님·버전 증가를 확인한다. `forked_from`은 호출자가 그 원본을 설치한 기록이 있을 때만, 그리고 원본이 `blocked`가 아닐 때만(`FORKED_FROM_BLOCKED`) 받는다. 마켓에서 설치한 매크로는 로컬 id가 원본 slug와 같아 그대로 올릴 수 없다: 올리기 화면이 "새 id로 복사해서 올리기"를 주고, 복사본에 원본 `macro_id`를 `files/market/forks/<새 id>.json`으로 남긴다(기존 "복제"도 같다). 앱은 그 원본의 설치가 지금 계정에 등록돼 있을 때만(`install_id`가 있고 다시 등록 대기가 아니고 `user_id`가 현재 사용자) `forked_from`을 보내고, 판단할 수 없으면 빼고 올리며 이유를 안내한다. 원본이 차단·`not_found`·실행 불가(`mayNotRun`)이면 복사와 올리기를 거부한다.
3. 위험도 `high`면 버전 `review = pending`, `macros.pending_version`만 갱신(공개 버전은 그대로). 아니면 `review = auto`, `published_version` 갱신. 관리자가 Studio에서 승인하면 `published_version`으로 옮긴다.

**둘러보기**: 공개된 것만, `retained_installs` 내림차순. Play 빌드는 `variant = full`을 숨긴다. 검색은 제목·요약 부분 일치(PostgREST 필터 값은 이스케이프).

**설치** (익명 가능, 사용자당 분당 10회·하루 50회)
1. 기기: 공개 버전의 YAML을 받아 `yaml_sha256`을 확인하고, 엔진 파서·검증기·`derive`를 돌린다. 하나라도 실패하거나 서버 `facts`와 다르면 설치하지 않는다. 앱의 레지스트리 버전이 `min_app_version`보다 낮으면 "앱을 업데이트해 주세요".
2. 설치 화면: 하는 일을 레지스트리 문장으로 풀어 보여 주고(언제/조건/실행), 권한·위험도·외부 전송 도메인(동적 주소는 그렇다고)·YAML 원문 보기.
3. 저장: 로컬 매크로 id가 겹치면 저장 직전 한 곳에서만 바꾼다. 매크로는 **꺼진 상태로** 저장한다(비밀 값이 비어 있고, 문자·알림 권한 안내는 사용자가 켤 때 거치도록). 마켓 연결 정보(마켓 id, slug, 버전, 설치 id, 받은 원문 해시, 기기 도출 위험도, 보고 기준점, 서버 상태)는 `files/market/links/<로컬 macroId>.json`(매크로 내용이 아니라 출처 정보). 비밀 변수는 비어 있으므로 "값을 넣어 주세요" 안내.
4. 서버 함수 `install`이 `installs` 행을 만든다. 저장은 됐는데 이 호출이 실패하면 매크로는 꺼 둔 채 남고 연결 정보에 설치 id가 없는 "서버 등록 대기"로 표시되며, 다음 동기화가 다시 등록한다.

**동기화**(`heartbeat`, 설치당 하루 2회까지, 실패하면 다음 날 재시도): 앱이 하루 한 번(기존 알람 장치) 마켓 출처 매크로마다 설치 id, 켜짐 여부, 지난 동기화 이후 실행 횟수, 지웠는지를 보낸다. 실패한 날은 6시간 뒤에 다시 시도한다. 서버는 켜져 있으면 `last_enabled_at`·`enabled_days`를, 지웠으면 `removed_at`을 갱신하고, 각 매크로의 `published_version`, `status`, `block_reason`을 돌려준다. 앱은 마지막 성공 시각을 기록하고 7일 넘게 실패하면 2절대로 처리한다.

**업데이트**: `published_version`이 기기의 연결 정보 버전보다 크면 "업데이트" 표시. 업데이트 화면은 변경 내용과 **기기가 도출한** 권한·위험도·도메인 차이를 보여 주고, 사용자가 눌러야 적용한다(M4는 자동 적용 없음). 늘어난 항목(권한·위험도·주소·하는 일)은 강조하고, 늘어난 것이 있으면 설치처럼 꺼진 상태로 저장해 "확인한 뒤 켜 주세요"를 안내한다(없으면 켜짐 상태 유지). 사용자가 넣어 둔 비밀 값은 새 버전이 그 값을 **옛 버전이 보내던 곳의 부분집합**으로만 보낼 때 남긴다(비밀 변수를 쓰는 단계의 도메인 집합을 옛·새 문서에서 각각 구한다. 동적 주소는 "동적", `var.set`·`call`로 넘기면 "어디든"). 아니면 값을 비우고 다시 넣게 하며, 남기는 값은 "token → api.example.com"처럼 보내는 곳을 한 줄 보여 준다. 설치 뒤 로컬에서 고쳤다면 원문 해시가 달라지므로 "고친 내용이 사라진다"고 경고한다.

**신고와 차단**: 신고 5건(5절의 신고 자격)이면 `hidden`(목록에서 빠짐, 설치된 기기는 계속 동작, 관리자가 되돌릴 수 있음). 관리자가 `blocked`로 바꾸면 다음 동기화에서 기기가 그 매크로를 끄고 사유를 보여 준다(다시 켤 수 없음, 지울 수는 있음). **차단은 기기에서 끝 상태다**: 이후 `not_found`나 다른 응답이 와도 풀리지 않고, 하트비트가 `ok`로 `published`·`withdrawn`·`hidden`을 명시적으로 돌려줄 때만(관리자가 차단을 해제한 경우) 풀린다. 차단·`not_found`인 매크로는 HTTP 단계, 실제 실행 시작, 전달 대기열 어디서도 요청을 보내지 않고, 대기 중인 요청은 지운다. 끄는 데 실패하면 연결 정보에 표시해 다음 동기화와 다음 앱 시작에서 다시 끈다.

**세션 교체와 다시 등록**: 갱신 토큰을 서버가 명시적으로 거부할 때(4xx `invalid_grant` 등)만 새 익명 계정을 만든다(네트워크·5xx·한도 오류는 세션을 바꾸지 않는다). 연결 정보는 등록한 사용자 id를 기록한다. 사용자 id가 바뀐 뒤의 `not_found`는 서버가 설치를 잃은 것이므로 끄지 않고 "다시 등록 필요"로 표시하고 `install`로 다시 등록한다(새 `install_id`로 바꿈, 한 번에 5개까지·45초 안에서만, 서버 한도 분당 10·하루 50을 넘지 않게 나눠 처리). 다시 등록이 `NOT_INSTALLABLE`·`NOT_FOUND` 같은 명시적 거부로 끝나면 그때 끄고 알린다(fail-closed). 다만 `VERSION_NOT_CURRENT`(기기의 버전이 이미 최신이 아님)는 끄지 않는다: "업데이트해야 다시 등록돼요"로 두고 실행만 막으며, 업데이트를 적용하면 새 버전으로 등록되어 풀린다. **계정이 바뀌어도 설치를 잇는다**: 다시 등록은 연결 정보의 옛 `install_id`를 `previous_install_id`로 보낸다. 서버는 그 행이 있고 `user_id`가 null(계정이 지워졌거나 떨어진 설치)이며 `device_hash`·`macro_id`가 요청과 같을 때만 행의 `user_id`를 호출자로 바꾸고 같은 id와 매크로 상태(`macro_status`·`published_version`·`block_reason`, `adopted: true`)를 돌려준다. 매크로 상태와 상관없이 옮기므로 `blocked`·`hidden`·`withdrawn`도 이어지고 차단이 계속 닿는다. 앱은 응답 상태를 그대로 반영한다(차단이면 끄고 알림, 작성자가 내린 매크로는 계속 실행). 조건이 안 맞으면(남의 행, 다른 기기·매크로, 아직 계정이 있는 옛 사용자의 행) 새로 등록하며, 그때 `install`이 거부하는 매크로(`hidden`·`withdrawn`·차단)는 `not_found`로 처리해 끈다. 작성자가 내린 링크를 보고 없이 응답 시각만 옮기는 특별 처리는 없다: 확인 시각은 서버가 답했을 때만 움직인다. 다시 등록(`VERSION_NOT_CURRENT` 포함)은 하루 한 번 시도하고, 서버가 답하면 마지막 응답 시각을 옮기고 7일 규칙을 푼다. 동기화 순서는 하트비트 반영, 7일 규칙, 등록 재시도다.

**계정 삭제**: 앱 설정에서 계정을 지울 수 있다(서버 함수 `delete_account`). 매크로 행은 지우지 않는다(지우면 차단이 사라지고 기기가 `blocked` 대신 `not_found`를 받으며 같은 slug를 다시 쓸 수 있게 된다). `owner`는 null이 된다. 상태가 `blocked`·`hidden`이 아닌 매크로는 `withdrawn`으로 바뀌어 둘러보기·설치·새 버전이 모두 막히고(slug는 계속 점유), 그 버전 행(올린 사람의 내용)은 지워진다. `blocked`·`hidden` 매크로의 버전 행은 증거로 남긴다. 설치 기록은 남기되, 삭제 전에 호출자의 설치에서 `ip_prefix_hash`와 `account_created_at`을 비우고(`device_hash`는 집계에 필요해 남긴다) `user_id`는 null이 된다. 동기화는 `withdrawn`을 `macro_status`로 돌려준다. 앱은 `blocked`면 끄고 알리고, `withdrawn`이면 계속 실행하며 "작성자가 내림, 업데이트 없음"을 표시하고, `not_found`면 끄고 알린다(fail-closed).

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
