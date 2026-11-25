# 딸깍 (dalkak)

Android 자동화 앱. 매크로는 YAML 파일이고, 매 실행의 결과가 기록으로 남는다.

- 설계서: [docs/specs/2026-11-25-dalkak-design.md](docs/specs/2026-11-25-dalkak-design.md)
- UI 디자인: [docs/DESIGN.md](docs/DESIGN.md)
- 개발 기록: [docs/DEVLOG.md](docs/DEVLOG.md)

## 구조

| 경로 | 내용 |
|---|---|
| `android/engine` | 순수 Kotlin 엔진. 매크로 파싱, 검증, 실행. Android 의존 없음 |
| `android/app` | Android 앱 (M2부터) |
| `tools/gate.sh` | 병합 전 검사 |

## 빌드와 검사

JDK 17 이상이 필요하다.

```sh
cd android && ./gradlew :engine:test   # 엔진 테스트
tools/gate.sh                          # 병합 전 전체 검사
```

## 진행 상태

M0(레포, 설계, 게이트)와 M1(엔진) 완료. M2(앱)는 뼈대까지 들어갔고 편집기와 실행 연결이 남았다. 단계 정의는 설계서 11절.
