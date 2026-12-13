# 딸깍 (dalkak)

Android 자동화 앱. 매크로는 YAML 파일이고, 매 실행의 결과가 기록으로 남는다.

- 설계서: [docs/specs/2026-11-25-dalkak-design.md](docs/specs/2026-11-25-dalkak-design.md)
- UI 디자인: [docs/DESIGN.md](docs/DESIGN.md)
- 개발 기록: [docs/DEVLOG.md](docs/DEVLOG.md)

## 구조

| 경로 | 내용 |
|---|---|
| `android/engine` | 순수 Kotlin 엔진. 매크로 파싱, 검증, 실행. Android 의존 없음 |
| `android/app` | Android 앱과 매크로 편집기, 실행 기록 |
| `server` | 마켓 서버 |
| `tools/open_dalkak.py` | PC에서 휴대폰 상태 확인과 설정 화면 열기 |
| `tools/gate.sh` | 병합 전 검사 |

## 빌드와 검사

엔진은 JDK 17 도구 체인을 사용한다. 전체 검사는 Android SDK 36과 Git Bash 또는 호환 셸이 필요하다. 아래 명령은 저장소 루트에서 실행한다.

```sh
(cd android && ./gradlew :engine:test)   # 엔진 테스트
tools/gate.sh                          # 병합 전 전체 검사
```

## 진행 상태

YAML·블록 편집, 매크로 실행과 기록, 위젯과 빠른 설정 타일, 마켓 설치·업데이트 기능이 들어 있다. 마켓 연결에는 별도 서버 설정이 필요하다. 단계별 구현 내역과 남은 작업은 [개발 기록](docs/DEVLOG.md)에서 확인할 수 있다.

## PC에서 앱 설치 없이 휴대폰 확인하기

Python 3.8 이상과 Android SDK Platform Tools가 필요하다. 실행 도구는 `ANDROID_HOME` 또는 `ANDROID_SDK_ROOT` 아래의 `platform-tools`, Windows 기본 SDK 위치인 `%LOCALAPPDATA%\Android\Sdk\platform-tools`, `PATH`에 등록된 절대 경로 순으로 adb를 찾는다.

1. 신뢰하는 PC에서 USB 또는 무선 디버깅 연결을 승인한다.
2. 저장소 루트에서 `python tools/open_dalkak.py devices`를 실행한다. 승인된 기기만 표시된다. 목록이 비어 있으면 USB 디버깅 승인 또는 같은 네트워크에서 무선 디버깅 페어링과 연결을 확인한다.
3. 아래 명령에서 `SERIAL`을 목록에 표시된 원하는 기기 번호나 연결 주소로 바꾼다.

```sh
python tools/open_dalkak.py --serial SERIAL battery
python tools/open_dalkak.py --serial SERIAL wifi
python tools/open_dalkak.py --serial SERIAL saver
```

`battery`는 배터리 잔량과 충전 상태를 조회한다. `wifi`와 `saver`는 휴대폰의 Wi-Fi·절전 설정 화면을 연다. 설정값은 휴대폰에서 직접 바꾼다. 제조사에 따라 지원하는 설정 화면이 다를 수 있다.

딸깍을 설치했다면 `battery` 대신 `play` 또는 `full`로 해당 버전을 열 수 있다. 실행할 매크로는 휴대폰에서 직접 고른다. 사용 후 디버깅을 끈다.

기기 없이 이 도구의 동작을 검사하려면 `python -B -m unittest discover -s tools`를 실행한다.
