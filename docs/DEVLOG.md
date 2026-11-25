# 개발 기록

## 2026-11-25 M0

- 이름 "딸깍(dalkak)", 패키지 `app.dalkak`. 상표 조사 안 함.
- 차별점을 "AI로 쉽게"에서 "믿을 수 있는 실행 + 품질 있는 마켓 + 텍스트 원본"으로 정함. 이유: MacroDroid 캡처 18장을 확인하니 AI 매크로 빌더, webhook, HTTP 서버, 로그, 플러그인, 템플릿 스토어가 이미 있음. 없는 것은 실행별 성공/실패 표시, 마켓 품질 관리, 텍스트 원본.
- 엔진을 순수 JVM 모듈로 분리. 이유: 실행 로직을 에뮬레이터 없이 테스트하기 위해.
- YAML이 유일한 원본. 이유: 블록·코드 양방향 편집과 git 관리가 구조적으로 보장됨.
- 빌드 도구는 Gradle 9.3.1 래퍼, Kotlin 2.2.10. 이유: 이 기기의 다른 프로젝트(phone-pc-control)에서 AGP 9.1.1과 함께 동작이 확인된 조합이고 로컬 캐시에 있음.
- 빌드 변형 `play`/`full` 분리 예정. 이유: Play 정책이 SMS 발송과 접근성 서비스를 제한함.
- 미정: 마켓 백엔드 서비스 선택(M4 착수 시 사용자 결정), 제작자 보상 풀 비율.

## 2026-11-25 M1

- 기존 Kotlin JVM 2.2.10과 Java 17 대상 설정을 사용했다. Maven Central의 안정 버전인 SnakeYAML Engine 3.2와 kotlinx-coroutines core/test 1.11.0을 사용했다. [SnakeYAML Engine](https://central.sonatype.com/artifact/org.snakeyaml/snakeyaml-engine/3.2), [kotlinx-coroutines-core](https://central.sonatype.com/artifact/org.jetbrains.kotlinx/kotlinx-coroutines-core/1.11.0), [kotlinx-coroutines-test](https://central.sonatype.com/artifact/org.jetbrains.kotlinx/kotlinx-coroutines-test/1.11.0)
- 형식 버전은 명시한다. 매크로 id는 소문자·숫자 묶음을 하이픈으로 연결하는 형태이고, 이름과 버전은 빈 문자열을 거부한다. 분기의 `then`, 반복의 `do`, 재시도 정책의 `max`는 필수다. 닫힌 스키마의 알 수 없는 키는 파싱 오류를 내고, 알 수 없는 타입 id는 검증 오류를 낸다. HTTP 본문·헤더, 변수의 맵 값과 호출 인자는 자유 키를 허용한다.
- YAML 입력은 UTF-8 256 KiB, 컬렉션 별칭 32개, 확장 노드 약 20,000개를 상한으로 둔다. 중복 키, 임의 태그, 다중 문서를 거부한다. 작성기는 2칸 들여쓰기와 고정 키 순서로 주석 없이 출력한다. 파싱된 값은 불변 스냅샷이며 정수·실수는 각각 `Long`·유한한 `Double`이다. 위치를 제외한 비교에서 JVM 숫자 너비를 YAML 숫자 형태로 정규화한다.
- 변수 타입은 `string`, `integer`, `number`, `boolean`, `map`, `list`다. 기본값은 리터럴이고 실행 인자가 덮어쓴다. 설정되지 않은 변수를 실제 실행에서 읽으면 단계가 실패한다. 단독 참조는 값의 타입을 보존하고 혼합 템플릿은 문자열로 한 번만 렌더링한다. 여는 구분자 없이 나타나는 `}}`는 JSON 본문 등에서 리터럴로 취급한다. 식은 비교·`contains`, `not`, `and`, `or` 순서로 결합하며 괄호가 우선한다.
- 8절에 상세 스키마가 없어 레지스트리에서 이름·기본값·권한을 확정했다. 예시로 `notify {title,text}`, `http.request {method,url,headers,body}`(기본 메서드 GET), `log {message}`, `var.set/var.equals {name,value}`, `expr {cond}`, `wait {for}`를 사용한다. `notification-listener`는 특별 접근권 ID다. Wi-Fi SSID 필터가 설정되어 있으면 정밀 위치 권한을 추가한다. 문자 수신·발송은 `full` 전용이다. [Android WifiInfo](https://developer.android.com/reference/kotlin/android/net/wifi/WifiInfo)
- 권한은 분기·반복·오류 처리까지 합산한다. 설치 확인에서 호출 대상을 제공하면 대상까지 순회하며 누락·불일치·순환·깊이 초과 시 결과 대신 오류를 반환한다. 다른 매크로를 실행할 수 있는 `call`은 높은 위험도로 분류한다.
- `retry.max`는 첫 시도 이후 추가 재시도 횟수이고, `backoff`는 고정 간격이며 생략 시 0ms다. `timeout`은 매 시도별 양의 기간이며 공통 정책 값은 리터럴이다. `wait.for`에는 기간을 반환하는 참조를 쓸 수 있다. 계속 진행하도록 설정된 실패는 단계에 기록하며 `on_error`는 실행을 중단한 최종 실패에만 실행한다. 복구 단계 실패는 별도 기록하고 원래 오류를 보존한다.
- `save_as`는 실행이 이어지는 모든 경로에서 확정된 결과만 이후 참조를 허용한다. 오류 처리에는 정상 경로의 저장값을 가정하지 않는다. 횟수 반복은 0에서 10,000까지 허용하며, while 반복에서 10,001번째가 필요하면 실패한다. 호출은 최대 8번 중첩하며 변수와 결과를 호출 단위로 분리한다. 호출 대상 id는 정적이고 선언한 변수에 인자를 전달한다. `stop`은 현재 매크로를 성공으로 종료한다.
- 드라이런은 핸들러·조건 프로브·대기 타이머 없이 실행 경로를 기록한다. 장치 상태나 핸들러 출력에 의존하는 분기·복구 경로는 가능 경로로 표시한다. 종료 콜백을 통해 취소된 코루틴에서도 기록을 인계할 수 있다.
- 기록용 입력·출력은 스냅샷으로 보관한다. 실행 중 발견한 비밀값의 리터럴과 컬렉션을 최종 기록 전반 및 재시도 오류에서 마스킹한다. 핸들러는 자체 로그에 비밀값을 남기거나 비밀값을 별도 인코딩해 오류나 출력으로 반환하지 않는다.
- 엔진은 앱이 전달한 트리거 이벤트에서 실행을 시작한다. 트리거 구독·OR 매칭, 동일 매크로 실행 큐, 시스템 실패 알림, 기록 저장, 오프라인 WorkManager 큐는 앱의 역할이다. 편집 저장에 쓰는 `write`는 기본값을 보존하고 공유용 `writeForShare`는 비밀 변수의 기본값을 제거한다.
