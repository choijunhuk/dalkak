# 개발 기록

## 2026-11-25 M0

- 이름 "딸깍(dalkak)", 패키지 `app.dalkak`. 상표 조사 안 함.
- 차별점을 "AI로 쉽게"에서 "믿을 수 있는 실행 + 품질 있는 마켓 + 텍스트 원본"으로 정함. 이유: MacroDroid 캡처 18장을 확인하니 AI 매크로 빌더, webhook, HTTP 서버, 로그, 플러그인, 템플릿 스토어가 이미 있음. 없는 것은 실행별 성공/실패 표시, 마켓 품질 관리, 텍스트 원본.
- 엔진을 순수 JVM 모듈로 분리. 이유: 실행 로직을 에뮬레이터 없이 테스트하기 위해.
- YAML이 유일한 원본. 이유: 블록·코드 양방향 편집과 git 관리가 구조적으로 보장됨.
- 빌드 도구는 Gradle 9.3.1 래퍼, Kotlin 2.2.10. 이유: 이 기기의 다른 프로젝트(phone-pc-control)에서 AGP 9.1.1과 함께 동작이 확인된 조합이고 로컬 캐시에 있음.
- 빌드 변형 `play`/`full` 분리 예정. 이유: Play 정책이 SMS 발송과 접근성 서비스를 제한함.
- 미정: 마켓 백엔드 서비스 선택(M4 착수 시 사용자 결정), 제작자 보상 풀 비율.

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
