# 딸깍(dalkak) 설계서

작성일 2026-11-25 · 상태: 승인 전 초안(사용자가 "바로 개발 시작"을 지시해 M1은 이 문서를 기준으로 진행)

## 1. 의도

Android 자동화 앱. 기준 제품은 MacroDroid. 기능 개수로는 이기지 않는다. 다음 세 가지로 이긴다.

1. **믿을 수 있는 실행**: 매 실행의 성공/실패, 단계별 결과, HTTP 응답, 재시도, 실패 알림이 보인다.
2. **품질 있는 마켓**: 실사용 기준 정렬, 검수, 설치 전 권한 표시, 버전 관리, 제작자 보상.
3. **매크로가 텍스트다**: YAML 파일이 유일한 원본. 블록 화면과 코드 화면은 같은 원본을 보는 두 방식.

사용자는 두 부류다. 처음 쓰는 사람은 템플릿 설치와 블록 편집으로 시작한다. 개발자는 YAML, git, webhook, `adb`, 실행 기록으로 깊게 쓴다. 한쪽을 위해 다른 쪽을 숨기지 않는다.

### 사용자가 정한 것

- MacroDroid보다 편하고 쉬워야 한다. 쉬움만 있으면 안 되고 개발자가 쓸 이유가 있어야 한다.
- 매크로를 공유하면 무료 한도가 늘어난다.
- 매크로가 다운로드되면 제작자가 수익을 얻는다. 목표는 계속 만들고 공유하는 생태계.
- 광고가 있다.

### 설계자가 정한 것 (사용자 미확인, 바꿀 수 있음)

- 이름 "딸깍(dalkak)", 패키지 `app.dalkak`. 상표 조사는 하지 않았다.
- Android 전용. iOS는 OS가 백그라운드 자동화를 막아 불가.
- Kotlin + Jetpack Compose, minSdk 26, targetSdk 35, compileSdk 36.
- 제작자 보상은 포인트로 시작하고 사용자가 모이면 현금 출금을 연다.
- 빌드 변형 2개: `play`(Play 정책 안전 범위)와 `full`(GitHub 배포, SMS·접근성 포함).
- 스크립트 액션(JS)과 플러그인 SDK는 마켓 검수 체계 이후.

## 2. 목표, 비목표, 실패 조건

**목표**

- 처음 쓰는 사람이 템플릿 설치부터 첫 실행 확인까지 2분 안에 한다.
- 실행이 실패하면 사용자가 원인을 실행 기록 한 화면에서 안다.
- 매크로 YAML을 PC에서 고쳐 넣어도 블록 화면이 그대로 그린다.

**비목표 (1차 범위 밖)**

- iOS, 웹 편집기, 팀 공유 기능
- 접근성 서비스 기반 UI 조작 (`full` 변형에서 M6 이후)
- 매크로 유료 개별 판매 (Play 결제 수수료와 환불 처리 때문에 보상 풀 방식만)

**실패 조건 (동작해도 실패로 본다)**

- 실행이 조용히 누락된다. 누락됐는지 알 방법이 없다.
- 공유 매크로가 사용자 모르게 SMS를 보내거나 알림 내용을 외부로 전송한다.
- 첫 화면이 기능 타일 나열이 된다.

## 3. 제약

- **Wi-Fi 켜기/끄기**: Android 10 이상에서 일반 앱은 직접 못 바꾼다. 설정 패널을 띄우는 것까지만 된다. 블루투스도 Android 13 이상에서 같다. 액션 이름과 설명에 이 한계를 적는다.
- **SMS 발송**: Play는 `SEND_SMS` 권한을 기본 SMS 앱 등 예외에만 허용한다. `play` 변형에서는 뺀다.
- **접근성 서비스**: Play 심사에서 용도 신고가 필요하고 거절이 잦다. 1차에서는 쓰지 않는다.
- **백그라운드 제한**: 제조사 배터리 최적화가 서비스를 죽인다. 포그라운드 서비스 + 상태 점검 화면으로 대응한다.
- **공유 매크로의 실행 코드**: Play 정책상 앱이 내려받은 코드를 실행하면 안 된다. 매크로는 선언형 설정이라 해당하지 않는다. JS 스크립트 액션은 인터프리터 안에서만, Android API 직접 접근 없이 돌려야 한다.

## 4. 고려한 접근

| 접근 | 장점 | 단점 | 판단 |
|---|---|---|---|
| A. YAML 원본 + 순수 Kotlin 엔진 모듈 + Compose 앱 | 엔진을 JVM에서 빠르게 테스트. 블록·코드 양방향이 구조적으로 보장됨 | 처음에 모델과 레지스트리 설계 비용 | **선택** |
| B. DB에 매크로 저장, YAML은 내보내기 전용 | 구현이 빠름 | 양방향 편집과 git 관리가 나중에 불가능. 차별점 3이 사라짐 | 탈락 |
| C. Flutter/React Native | UI 개발이 빠름 | 트리거·서비스·권한 대부분이 네이티브 코드라 이득이 작음 | 탈락 |

A를 고른 이유: 차별점 1과 3이 엔진 구조에서 나온다. 엔진이 Android에 묶이지 않으면 실행 로직 전체를 에뮬레이터 없이 검증할 수 있다.

## 5. 구조

```
dalkak/
  android/
    engine/   순수 Kotlin(JVM). Android 의존 없음.
    app/      Android 앱. Compose UI, 서비스, 트리거, 액션 구현.
  docs/       설계, 디자인, 개발 기록
  tools/      gate.sh
  server/     마켓 백엔드 (M4에서 추가)
```

### 5.1 engine 모듈

| 구성 | 역할 |
|---|---|
| `model` | `MacroDoc`, `Trigger`, `Condition`, `Step`, `VarDecl`. 불변 데이터. |
| `registry` | 트리거·조건·액션 정의 목록. 각 정의는 id, 파라미터 스키마, 필요 권한, 위험도, 한국어 이름, 검색어를 가진다. |
| `yaml` | `MacroParser`(YAML → 모델, 오류에 줄·열 포함), `MacroWriter`(모델 → 정규 형식 YAML). |
| `validate` | 알 수 없는 타입, 누락·잘못된 파라미터, 선언되지 않은 변수, 권한 목록 도출. |
| `expr` | `{{ }}` 템플릿 치환과 조건식 평가. |
| `run` | `Executor`, `RunContext`, `RunRecord`, 재시도·타임아웃·취소. |
| `spi` | `ActionHandler`, `ConditionProbe`, `Clock`. 앱이 구현한다. |

레지스트리가 단일 출처다. 편집기 검색, 유효성 검사, 설치 전 권한 표시, 문서가 모두 여기서 나온다. 새 액션을 추가할 때 고칠 곳은 레지스트리 정의 1개와 앱의 핸들러 1개다.

### 5.2 app 모듈

| 구성 | 역할 |
|---|---|
| `store` | 매크로는 앱 파일 디렉터리의 `<id>.yaml`. 사용자가 지정한 폴더와 동기화(SAF). |
| `runlog` | Room. 실행 기록과 단계 기록. 보관 한도 설정. |
| `service` | 포그라운드 서비스. 트리거 등록과 해제, 실행 큐. |
| `triggers` | 트리거별 Android 구현. |
| `actions` | `ActionHandler` 구현. |
| `health` | 서비스 생존, 알림 접근 권한, 배터리 최적화 예외, 정확한 알람 권한 점검. |
| `ui` | Compose 화면. [DESIGN.md](../DESIGN.md) 참조. |

## 6. 매크로 형식

파일 하나가 매크로 하나다. 확장자 `.yaml`.

```yaml
dalkak: 1                      # 형식 버전
id: booth-deposit              # 소문자, 숫자, 하이픈
name: 입금 알림 전달
version: 1.0.0
description: 은행 입금 알림을 서버로 보낸다.
enabled: true

vars:
  endpoint: { type: string, default: "https://example.com/deposit" }
  token: { type: string, secret: true }     # 내보내기와 공유 시 값이 지워진다

when:                          # 하나라도 맞으면 시작
  - notification.received:
      app: com.shinhan.sbanking
      text_contains: 입금

if:                            # 전부 맞아야 실행
  - battery.above: { percent: 5 }

do:
  - http.request:
      method: POST
      url: "{{vars.endpoint}}"
      headers: { Authorization: "Bearer {{vars.token}}" }
      body: { text: "{{trigger.text}}", at: "{{run.started_at}}" }
      timeout: 15s
      retry: { max: 3, backoff: 10s }
      save_as: res
  - if:
      cond: "{{res.status}} >= 400"
      then:
        - notify: { title: 전달 실패, text: "서버 응답 {{res.status}}" }

on_error:                      # 어느 단계든 최종 실패하면 실행
  - notify: { title: "{{macro.name}} 실패", text: "{{error.message}}" }
```

### 규칙

- 최상위 키: `dalkak`, `id`, `name`, `version`, `description`, `enabled`, `vars`, `when`, `if`, `do`, `on_error`. 그 외 키는 오류다.
- `when`, `if`, `do`, `on_error`의 각 항목은 키가 하나인 맵이다. 키가 타입 id, 값이 파라미터다.
- 기간은 `500ms`, `15s`, `5m`, `2h` 형식.
- 모든 액션 공통 파라미터: `timeout`, `retry { max, backoff }`, `save_as`, `continue_on_error`.
- 제어 단계: `if { cond, then, else }`, `repeat { times | while, do }`(반복 상한 10,000), `call { macro, args }`(호출 깊이 상한 8), `wait { for }`, `stop`.
- `{{ }}` 안에서 쓸 수 있는 이름: `vars.*`, `trigger.*`, `run.*`, `macro.*`, `error.*`, `save_as`로 저장한 이름.
- 조건식: 비교(`==`, `!=`, `<`, `<=`, `>`, `>=`), `contains`, `and`, `or`, `not`, 괄호. 그 이상은 지원하지 않는다.
- 비밀 변수 값은 실행 기록에 `***`로 남는다.

### 정규 형식

`MacroWriter`는 키 순서와 들여쓰기를 고정한다. 블록 화면에서 저장하면 정규 형식으로 다시 쓴다. 이때 사용자가 직접 쓴 주석은 지워진다. 코드 화면에서 저장하면 원문 그대로 저장한다. 블록 화면으로 넘어갈 때 주석이 지워진다는 것을 한 번 알린다. (주석 보존은 필요해지면 추가)

## 7. 실행 모델

1. 트리거가 이벤트를 만든다. 이벤트는 `trigger.*` 값을 담는다.
2. 서비스가 매크로의 `if`를 평가한다. 하나라도 거짓이면 `skipped`로 기록하고 끝낸다.
3. `Executor`가 `do`를 순서대로 실행한다. 단계마다 `StepRecord`를 남긴다.
4. 단계가 실패하면 `retry` 규칙대로 다시 시도한다. 최종 실패 시 `continue_on_error`가 없으면 실행을 멈추고 `on_error`를 실행한다.
5. `RunRecord`를 저장한다. 실패면 실패 알림을 띄운다(매크로별로 끌 수 있음).

**RunRecord**: 실행 id, 매크로 id와 버전, 트리거 종류, 시작·종료 시각, 상태(`success`, `failed`, `skipped`, `cancelled`), 단계 기록 목록.

**StepRecord**: 단계 경로(예: `do[1].then[0]`), 타입, 상태, 시도 횟수, 소요 시간, 입력 요약, 출력 요약, 오류 메시지.

**동시성**: 같은 매크로의 실행이 겹치면 기본은 줄 세우기. 매크로에 `concurrency: queue | drop | parallel`을 둘 수 있다(M2).

**네트워크 실패**: 기기가 오프라인이면 `http.request`는 즉시 실패하지 않고 WorkManager 대기열로 넘겨 연결되면 보낸다(`retry.when_offline: queue`, M3). 입금 알림 전달 같은 용도에서 누락을 막는 핵심 기능이다.

## 8. 트리거, 조건, 액션 범위

`play` 변형 기준 1차 목록. `full` 전용은 표시했다.

**트리거**: `manual`(앱, 위젯, 빠른 설정 타일), `time.at`, `time.every`, `battery.level`, `power.connected`, `power.disconnected`, `wifi.connected`, `wifi.disconnected`, `notification.received`, `boot.completed`, `intent.received`(`adb shell am broadcast`), `webhook`(M4, 서버 중계 필요), `sms.received`(full)

**조건**: `battery.above`, `battery.below`, `time.between`, `day.of_week`, `wifi.is_connected`, `power.is_charging`, `var.equals`, `expr`

**액션**: `notify`, `http.request`, `var.set`, `log`, `wait`, `vibrate`, `tts.speak`, `volume.set`, `ringer.set`, `app.open`, `url.open`, `clipboard.set`, `settings.open_panel`, `flashlight.set`, `macro.enable`, `macro.disable`, `sms.send`(full)

각 정의의 위험도: `low`(화면·소리), `medium`(네트워크 전송, 알림 내용 읽기), `high`(SMS, 다른 매크로 제어). 설치 화면이 이 값으로 경고를 그린다.

## 9. 마켓 (M4)

**목록 정렬 기준**: 7일 유지 설치 수(설치 후 7일 뒤에도 켜져 있는 수). 다운로드 수는 조작이 쉬워 쓰지 않는다.

**올리기**: 비밀 변수 값 제거 → 자동 검사(유효성, 권한 도출, 위험도) → 위험도 `high`가 있으면 사람 검수 대기, 없으면 바로 공개.

**설치 화면**: 이 매크로가 하는 일을 문장으로 풀어 보여 준다("신한 앱 알림을 읽습니다", "example.com으로 데이터를 보냅니다"). 외부 전송 주소는 도메인을 그대로 표시한다. YAML 원문 보기 버튼이 있다.

**버전**: 제작자가 새 버전을 올리면 설치한 사람에게 변경 내용이 뜬다. 권한이 늘어난 업데이트는 자동 적용하지 않는다.

**fork**: 설치한 매크로를 고쳐 다시 올리면 원본 링크가 남는다.

**신고와 차단**: 신고 누적 시 숨김. 차단된 매크로는 설치된 기기에서도 꺼지고 사유가 표시된다.

**백엔드**: 사용자 계정, 매크로 저장, 통계 집계, 검수 대기열이 필요하다. 외부 서비스 선택은 M4 착수 시 사용자 결정 사항이다(유료 서비스 여부 때문).

## 10. 요금과 보상 (M5)

| 항목 | 내용 |
|---|---|
| 무료 | 켜 둔 매크로 5개, 마켓 탭 배너 광고 |
| 공유 보상 | 공개된 매크로 1개당 슬롯 +1 (최대 +10). 7일 유지 설치 10 이상인 매크로만 인정 |
| 초대 보상 | 초대받은 사람이 매크로 1개를 7일 유지하면 양쪽 슬롯 +2 (최대 +10) |
| Pro 구독 | 매크로 무제한, 광고 없음, 실행 기록 보관 90일(무료 7일) |
| 제작자 포인트 | 월 수익(광고 + 구독)의 일정 비율을 풀로 모아 7일 유지 설치 수 비례로 분배. 포인트는 Pro 기간으로 교환. 현금 출금은 이후 |

광고는 실행 흐름(편집기, 실행 기록, 알림)에 넣지 않는다. 자동화 도구에서 실행을 방해하는 광고는 신뢰를 깬다.

**어뷰징 대응**: 유지 설치는 기기 단위로 1회만 센다. 같은 계정·같은 기기의 자기 설치는 제외. 급증 패턴은 분배에서 보류.

## 11. 단계

| 단계 | 내용 | 완료 기준 |
|---|---|---|
| M0 | 레포, 설계서, 게이트 | 게이트 통과 |
| M1 | engine: 모델, 레지스트리, 파서, 작성기, 검증, 식 평가, 실행기 | JVM 단위 테스트로 6·7절 규칙 검증 |
| M2 | app 뼈대: 매크로 목록, 편집기(블록·코드), 실행 기록, `manual` 트리거와 기본 액션 6종 | 에뮬레이터에서 매크로 작성 → 실행 → 기록 확인 |
| M3 | Android 트리거·액션 전체, 포그라운드 서비스, 상태 점검, 오프라인 대기열 | 실기기에서 알림 → HTTP 전달 24시간 누락 0 |
| M4 | 마켓 서버와 클라이언트, webhook | 올리기 → 검사 → 설치 → 업데이트 |
| M5 | 요금, 광고, 보상 | 결제 테스트 트랙 통과 |
| M6 | AI 매크로 생성, 스크립트 액션, 플러그인 SDK, `full` 변형의 접근성 | 별도 설계 |

## 12. 구현자에게 맡기는 것

- YAML 라이브러리 내부 사용 방식(줄·열 정보를 얻을 수 있어야 한다)
- 조건식 파서 구현 방식
- 패키지 내부 클래스 분할
- 테스트 케이스 구성 (6·7절 규칙을 빠짐없이 덮어야 한다)
