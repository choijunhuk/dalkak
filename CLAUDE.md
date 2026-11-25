# dalkak

Android 자동화 앱. 설계서 `docs/specs/2026-11-25-dalkak-design.md`, UI `docs/DESIGN.md`를 먼저 읽는다.

## 규칙

- 병합은 `tools/gate.sh` 통과 + 독립 리뷰 후에만 한다.
- `android/engine`은 순수 JVM이다. `android.*`, `androidx.*`를 import하지 않는다.
- 매크로 YAML이 유일한 원본이다. 매크로 내용을 DB에 따로 저장하지 않는다.
- 트리거·조건·액션을 추가할 때는 레지스트리 정의와 핸들러를 함께 추가하고 테스트를 쓴다.
- 결정과 그 이유는 `docs/DEVLOG.md`에 날짜와 함께 적는다.
- 작업은 `.worktrees/<branch>`의 git worktree에서 하고 `main`에 직접 커밋하지 않는다.

## SENSITIVE_PATHS

서로 다른 모델 2개의 리뷰가 필요한 경로.

- `android/engine/**` (핵심 판정 로직: 파싱, 검증, 권한 도출, 실행)
- `android/app/src/**/service/**`, `android/app/src/**/triggers/**` (백그라운드 실행)
- `android/app/src/**/actions/**` (기기와 외부에 효과를 내는 코드)
- `android/app/src/main/AndroidManifest.xml` (권한 선언)
- `server/**` (계정, 결제, 보상 분배)
- `tools/gate.sh`

## 명령

```sh
cd android && ./gradlew :engine:test
tools/gate.sh
```
