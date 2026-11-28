# 딸깍 마켓 서버 (M4a-1)

Supabase 로컬 스택 위에 만든 마켓 서버. 설계는 `docs/specs/2026-11-28-dalkak-market-design.md`, 결정과 이식 메모는 `docs/DEVLOG.md`의 "M4a-1 마켓 서버".

| 경로 | 내용 |
|---|---|
| `supabase/config.toml` | 익명 로그인, 이메일 OTP, 수동 연결, 캡차 자리, 함수별 `verify_jwt` |
| `supabase/migrations/` | 표·RLS(`..01`), 규칙 함수·트리거(`..02`), `pg_cron` 일정(`..03`) |
| `supabase/functions/_shared/` | 엔진의 `derive`·`check`·`normalize`·`CredentialRules` TypeScript 이식, `registry.json` 복사본 |
| `supabase/functions/{publish,install,heartbeat,report,delete_account}` | 서버 함수 |
| `supabase/tests/*.sql` | pgTAP (`supabase test db`) |
| `tests/` | 함수 테스트 (Python 표준 라이브러리만), 골든 말뭉치 복사본 `tests/golden/` |
| `scripts/sync-market-data.sh` | 엔진 내보내기를 이 폴더로 복사 |

## 실행 (로컬, Docker 필요)

```sh
cd server
supabase start                       # 데이터베이스, 인증, API, 메일함(mailpit :54324). 끝에 키가 나온다
supabase functions serve             # 다른 터미널에서. 함수 5개를 http://127.0.0.1:54321/functions/v1/ 에 띄운다

supabase test db                     # pgTAP (7개 파일)
cd tests && python3 -m unittest discover -v    # 함수 테스트: 골든 50건 + 흐름 + 레지스트리 복사본 확인

supabase stop --no-backup            # 끝낼 때 (로컬 데이터를 버린다)
```

`supabase test db`는 처음 한 번 `pg_prove` 이미지를 내려받는다. 테스트는 로컬 데이터를 지우지 않고 자기 행만 본다. 처음 상태로 돌리려면 `supabase db reset`.

함수 비밀 값은 `supabase/functions/.env`에서 읽는다. 처음 한 번 `cp supabase/functions/.env.example supabase/functions/.env`로 만든다(로컬 전용 소금 값이라 비밀은 아니지만 `.env`는 저장소에 넣지 않는다). `SUPABASE_URL`, `SUPABASE_SERVICE_ROLE_KEY`, `SUPABASE_ANON_KEY`는 Supabase가 넣어 준다.

## 엔진이 바뀌면

레지스트리나 골든 말뭉치를 고친 뒤:

```sh
server/scripts/sync-market-data.sh   # Gradle로 :engine:exportMarketData를 돌리고 registry.json과 골든을 복사한다
```

`tests/test_registry_sync.py`가 복사본의 `contentHash`를 엔진의 `MarketRegistry.CONTENT_HASH`와 비교하고, 내보내기 결과가 있으면 바이트까지 비교한다. 복사본이 낡았으면 실패한다.

## API 요약

모든 함수는 `POST`, JSON 본문, `Authorization: Bearer <사용자 토큰>`(익명 로그인 토큰 포함). 실패는 `{"error": "<고정 코드>"}`뿐이다(내부 메시지 없음).

- `publish` `{slug, version, yaml, title?, summary?, changelog?, forked_from?, dry_run?}`: 이메일 연결 계정만, 시간당 10회. `dry_run`은 쓰지 않고 `{facts, issues}`만 돌려주며 시간당 300회. 검사에 걸리면 422 `CHECK_FAILED`와 `issues`.
- `install` `{macro_id, version, device_hash, previous_install_id?}`: 익명 가능. `previous_install_id`가 있고 그 설치 행이 계정 없음(`user_id` null)·같은 `device_hash`·같은 `macro_id`이면 새 행을 만들지 않고 그 행을 호출자에게 옮겨 같은 `install_id`와 `macro_status`·`published_version`·`block_reason`(`adopted: true`)을 돌려준다. 차단·숨김·내려간 매크로도 옮긴다(차단이 계속 닿게). 남의 행·다른 기기·다른 매크로면 옮기지 않고 아래처럼 새로 등록한다. `publish`의 `forked_from`이 `blocked` 매크로면 `FORKED_FROM_BLOCKED`(422). 분당 10·하루 50회(계정), 하루 300회(IP 접두). 공개된 현재 버전만. 클라이언트 주소는 함수 환경 변수 `CLIENT_IP_HEADER`(기본 `cf-connecting-ip`)가 가리키는 헤더 하나만 읽는다. `x-forwarded-for`는 읽지 않는다. 헤더가 없거나 읽을 수 없으면 공용 키 `unknown`으로 같은 하루 300회를 센다.
- `heartbeat` `{installs: [{install_id, enabled, runs, removed}]}`: 설치당 하루 2회(없는 설치 id도 같은 한도), 사용자당 하루 20회 호출. 항목은 `install_id` 순으로 처리되고 결과도 그 순서다. 각 설치의 `published_version`, `macro_status`(`published`·`pending_review`·`hidden`·`blocked`·`withdrawn`), 차단이면 `block_reason`을 돌려준다. 검수 대기 버전은 나오지 않는다. 모두 한도에 걸리면 429. `enabled_days`는 설치 후 7일 안의 켜진 날만 센다.
- `report` `{macro_id, reason}`: 이메일 연결 계정이고 그 매크로를 설치한 적이 있어야 한다. 5건이면 `hidden`.
- `delete_account` `{}`: 계정을 지운다. 올린 매크로 행은 지우지 않는다(차단이 사라지면 안 되므로). `blocked`·`hidden`이 아닌 매크로는 `withdrawn`이 되어 둘러보기·설치·새 버전이 막히고 버전 행(올린 내용)이 지워진다. slug는 계속 점유된다. `blocked`·`hidden` 매크로의 버전 행은 증거로 남는다. 설치 기록은 남고, 호출자의 설치에서 `ip_prefix_hash`·`account_created_at`이 비워지며 `user_id`는 null이 된다(`device_hash`는 집계용으로 남는다).
- 관리자 승인: `select approve_version('<macro id>', '<version>');` (`profiles.is_admin` 계정, 서비스 역할, 또는 Studio SQL 편집기 같은 직접 연결).

둘러보기는 PostgREST를 그대로 쓴다(anon 키 또는 익명 로그인 토큰):

```
GET /rest/v1/macros?select=id,slug,title,summary,published_version,variant,retained_installs,macro_versions(version,facts)
                    &order=retained_installs.desc&variant=eq.any     # Play 빌드는 variant=eq.any
                    &or=(title.ilike.*검색어*,summary.ilike.*검색어*)  # 검색어는 URL 인코딩, 와일드카드 *와 쉼표·괄호는 앱이 걸러서 보낸다
GET /rest/v1/macro_versions?macro_id=eq.<id>&version=eq.<published_version>&select=yaml,yaml_sha256,facts,min_app_version
```

`macros`는 열 단위로만 읽힌다(`id, slug, title, summary, published_version, status, variant, retained_installs, created_at, updated_at, forked_from`). `select=*`, `owner`, `pending_version`, `block_reason`은 거부된다. 목록 쿼리에 `yaml`을 넣지 않는다(응답 크기). API `max_rows`는 100이다. 소유자가 자기 매크로(대기 버전 포함)를 보려면 `POST /rest/v1/rpc/my_macros`(로그인한 사용자만, 자기 행만).

## 호스팅 배포 전 체크리스트 (M4a-4)

로컬 설정은 호스팅에 자동으로 옮겨지지 않는다. 대시보드에서 직접 맞춘다.

1. **익명 로그인**: Authentication > Sign In / Providers > Allow anonymous sign-ins 켜기.
2. **수동 연결**: 같은 곳의 "Allow manual linking" 켜기(익명 계정에 이메일을 붙이는 데 필요).
3. **이메일 확인**: "Confirm email" 켜기. 꺼져 있으면 코드 없이 이메일이 연결된 것으로 처리되어 `publish`·`report`의 계정 검사가 무의미해진다.
4. **이메일 OTP 서식**: Authentication > Emails에서 "Change email address"와 "Magic link" 서식에 `{{ .Token }}`(6자리 코드)을 넣는다. `supabase/templates/`의 두 파일을 그대로 붙여 넣으면 된다.
5. **SMTP**: 사용자 지정 SMTP(기본 메일은 팀원에게만, 시간당 2통). 발송 한도(`email_sent`)도 맞춘다.
6. **캡차**: Authentication > Attack Protection > Cloudflare Turnstile 켜기. 앱은 익명 로그인과 OTP 요청에 토큰을 실어야 한다(`gotrue_meta_security.captcha_token`). 로컬 `config.toml`의 `[auth.captcha]`가 같은 자리다.
7. **함수 비밀 값**: `supabase secrets set IP_HASH_SALT=<긴 무작위 값>`. 서비스 역할 키는 Supabase가 함수 환경에 넣어 주며 앱에 넣지 않는다.
8. **함수 배포**: `supabase functions deploy`(사용자가 직접). `config.toml`의 `verify_jwt = true`가 함께 적용된다.
9. **마이그레이션**: `supabase db push`(사용자가 직접). 먼저 로컬에서 `supabase db reset`과 두 가지 테스트가 통과해야 한다.
10. **pg_cron**: `..03` 마이그레이션이 확장을 켜고 일정 두 개를 만든다. 호스팅에서는 Integrations > Cron에서 `market-retained-installs`, `market-cleanup-anonymous`가 보이고 실행 기록이 쌓이는지 확인한다. 무료 플랜 가능 여부는 이 확인으로 정한다.
11. **관리자**: 본인 계정으로 한 번 올리거나 로그인한 뒤 `update public.profiles set is_admin = true where id = '<본인 uid>';`.
12. **플랜**: 실사용자 전에 Pro로(무료는 7일 활동이 없으면 정지, 백업 없음).
13. **클라이언트 IP 헤더**: 호스팅 Edge Function에서 실제로 어떤 헤더에 클라이언트 주소가 오는지 M4a-4에서 확인하고 `supabase secrets set CLIENT_IP_HEADER=<헤더 이름>`을 맞춘다(기본 `cf-connecting-ip`). 틀리면 모든 호출이 `unknown` 키 하나로 묶여 하루 300회 설치 한도를 함께 쓴다.
