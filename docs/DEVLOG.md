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

M1 리뷰 후 6·7절에 반영할 규칙

- `secret: true`는 `string` 변수에만 허용한다.
- 실행 기록의 문자열 값에서 비밀 원문과 JSON 이스케이프, URL 인코딩(공백은 `%20` 또는 `+`), 표준·URL 안전 Base64(패딩 유무 모두)를 가린다.
- 기록된 맵의 키도 값과 같은 규칙으로 가리며 충돌하면 접미사를 붙여 모든 항목을 보존한다. 단계 경로·타입, 매크로 id·버전, 트리거 타입, 실행 id는 원래 값을 보존한다.
- 기록된 숫자와 불리언은 문자열 표현이나 정규화한 소수 표현 전체가 비밀값과 일치하면 `***`로 표시한다.
- 임의의 퍼센트 인코딩은 `+`를 그대로 두는 경우와 공백으로 바꾸는 경우를 모두 디코딩해 검사한다. 기존 인코딩 패턴으로 가리지 못한 비밀값을 발견하면 기록 문자열 전체를 가린다.
- 고정된 비밀값 집합에 대해 원문과 디코딩 결과를 선형 시간에 검사한다.
- 기록 문자열은 마스킹 후 8,192자까지 보여 주며 경계의 `***`는 온전히 표시한다. 리스트와 맵은 앞의 200개 항목까지 보여 주고 생략 개수를 남긴다. 단계 간 전달값에는 이 제한을 적용하지 않는다.
- YAML 작성기는 UTF-8 출력이 256 KiB를 넘는 순간 중단한다. 파서는 확장 노드 수와 스칼라·키 바이트 수의 합을 입력 바이트 수의 4배로, 위치 경로의 UTF-16 단위 수를 32배로 제한한다.
- `retry.max`는 최대 10회, `retry.backoff`는 최대 1시간이며, 검증과 실행 모두에서 상한을 적용한다.
- 빈 문자열은 마스킹 대상에서 제외한다.
- 네 글자 미만의 비밀값은 원문이나 인코딩이 문자열 값 전체와 일치할 때만 가리며, 짧은 기본값에는 검증 경고를 표시한다.
- 액션 핸들러는 인자로 받은 값을 변환해 반환하거나 예외 메시지에 넣지 않는다.
- 액션 핸들러는 취소에 협조하고 블로킹 호출은 인터럽트 가능하게 감싼다. 기한이 지난 반환은 시간 초과로 처리하며 `save_as`를 갱신하지 않는다.
- 레지스트리의 파라미터 제약은 리터럴 검증과 템플릿 값을 해석한 뒤의 실행 검증에 모두 적용한다.
- `var.set`의 리터럴 값은 선언된 변수 타입에 맞아야 한다.
- 조건식의 따옴표 안에 있는 `{{`는 치환 없이 리터럴로 평가하며 검증 경고를 표시한다.
- 출력 필드가 알려진 내장 액션의 `save_as`에서 존재하지 않는 필드를 참조하면 검증 오류로 처리한다.
- YAML 작성기는 안전한 인용 방식 중 짧은 것을 사용하고 출력 불가 문자를 이스케이프한다. 입력과 정규 출력 모두 UTF-8 256 KiB 이하여야 한다.
- `wait`, `log`, `var.set`은 액션으로 표현하고 `if`, `repeat`, `call`, `stop`은 각각의 제어 단계로 표현한다.
- YAML 위치는 오류 표시용으로 보관하며 모델의 동등성이나 해시에는 포함하지 않는다.
- 매크로와 실행 모델의 컬렉션은 생성과 복사 시 중첩 값까지 불변 스냅샷으로 보관한다.
- 분기·반복·호출에 걸쳐 실행 단계 100,000개를 허용한다. 한도 초과 시 실행이 실패하고 별도의 100,000단계 한도 안에서 `on_error`를 실행한다. 기록에는 처음 1,000개와 마지막 1,000개 단계 및 생략 개수를 남긴다.
- `retry.max`는 첫 시도 이후 추가 재시도 횟수다. UI에서도 “추가 재시도 횟수”로 표시한다.
- 최상위 `if` 조건 평가 중 예외가 나면 실행이 실패한다. `on_error`는 `do` 단계 실패를 처리한다.

## 2026-11-25 M2a

- 앱 모듈 뼈대: Gradle 모듈, 테마, 탭 4개, 빈 상태 화면. 엔진 API는 아직 호출하지 않는다(`:engine` 의존만 선언).
- 플러그인: AGP 9.1.1(이 기기 다른 프로젝트에서 동작 확인된 값), Compose 컴파일러 플러그인 `org.jetbrains.kotlin.plugin.compose` 2.2.10(Kotlin과 같은 버전). AGP 9는 Kotlin을 내장하므로 `org.jetbrains.kotlin.android`를 적용하지 않는다. 출처: developer.android.com/build/migrate-to-built-in-kotlin, version-upgrade-strategies.
- 라이브러리: Compose BOM 2026.06.01, activity-compose 1.13.0, navigation-compose 2.9.8. 출처: developer.android.com/develop/ui/compose/bom/bom-mapping(최신 2026.11.01), dl.google.com Maven 메타데이터.
- 최신 BOM(2026.11.01, 2026.09.00)과 navigation-compose 2.10.x는 `compileSdk 37` 이상을 요구해 compileSdk 36에서 `checkAarMetadata`가 실패한다. 이 기기에는 android-36까지만 설치돼 있고 compileSdk 36이 지시값이라 compileSdk 36에서 통과하는 가장 새 조합(BOM 2026.06.01, navigation 2.9.8)을 골랐다. SDK 37로 올릴 때 함께 올린다.
- 아이콘은 목업의 SVG 경로를 `ImageVector`로 옮겼다(`DalkakIcons`). material-icons-extended를 쓰지 않아 APK가 커지지 않는다.
- M3 `outline`에는 `outlineStrong`(3:1 경계)을, `outlineVariant`에는 DESIGN.md의 `outline`(장식 구분선)을 넣었다. 역할 색과 `success`, `warning`은 `LocalDalkakColors`로 제공한다. `onPrimary`는 DESIGN.md 표에 없어 목업 값을 쓴다.
- `allowBackup=false`: lint `DataExtractionRules` 경고가 남는다(Android 12+ 규칙 파일을 추가하면 minSdk 26에서 `UnusedAttribute` 경고가 대신 생긴다). 백업 정책(매크로 YAML 백업)은 설정 "파일" 묶음을 만들 때 정한다.
- 홈 상단의 "켜짐" 알약은 넣지 않았다. 서비스가 없는 지금은 거짓 표시가 되기 때문이다. 서비스 상태가 생기면 추가한다.
- 마켓 "준비 중" 화면에는 버튼이 없다. 할 수 있는 행동이 아직 없다.
- 구현 시점에는 빌드, 단위 테스트, lint만 확인했다. 이후 에뮬레이터(720x1280, API 36)에 설치해 탭 4개와 라이트·다크 홈 화면을 스크린샷으로 확인했다.
- 리뷰 반영: FAB를 `primary` 배경, 그림자 없음으로 고쳤다. `EmptyState`는 동작이 없으면 버튼을 그리지 않는다. `RoleLine`의 문장이 줄바꿈돼도 막대가 전체 높이를 따라간다.
