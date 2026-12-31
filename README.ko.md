# RootlessJamesDSP (Anti-Stutter & PAE Fork)

[English](README.md) | **한국어**

[![GitHub release](https://img.shields.io/github/v/release/star123456789k/RootlessJamesDSP?include_prereleases&label=latest%20release)](https://github.com/star123456789k/RootlessJamesDSP/releases)
[![Build](https://img.shields.io/github/actions/workflow/status/star123456789k/RootlessJamesDSP/build.yml?branch=master)](https://github.com/star123456789k/RootlessJamesDSP/actions/workflows/build.yml)
[![License](https://img.shields.io/github/license/star123456789k/RootlessJamesDSP)](LICENSE)

[evoeram/Loundess-PEQ-RootlessJamesDSP](https://github.com/evoeram/Loundess-PEQ-RootlessJamesDSP) (원작: [timschneeb/RootlessJamesDSP](https://github.com/timschneeb/RootlessJamesDSP)) 기반의 개인 포크입니다. **루트리스 끊김 방지**, **통합 Auto-Preamp**, **Dual-Bus 8ch PAE (LiveProg → Convolver)**, **한국어 UX 개선**에 집중했습니다.

---

## 이 포크의 변경 사항

### 1. 끊김 방지 루트리스 오디오 파이프라인
- 2-스레드 직접 링 버퍼(`DirectAudioRingBuffer`) 및 제로카피 JNI DSP(`processFloatDirect`) 적용
- `THREAD_PRIORITY_URGENT_AUDIO` 강제 적용, ADPF 힌트 세션, AudioTrack 프리필 및 AudioRecord 4배 버퍼 확보
- CMake `-O3 -ftree-vectorize` 및 ARM NEON 최적화 (`isfinite` 안전 가드 유지를 위해 `-Ofast` 제거)
- 블루투스 샘플레이트 고정, 무음 게이트 연동 `WAKE_LOCK`, TPDF 디더 PCM16 출력
- Android 14+ 전체 화면 캡처 고정(`createConfigForDefaultDisplay()`)으로 다른 앱 무음화 방지
- 선택된 기기 프로필이 비활성일 때 `MediaProjection`을 점유하지 않는 대기 모드 적용

### 2. 리미터 제거 및 통합 Auto-Preamp
- 기존 리미터(`JLimiter`)를 제거하고 상단 출력 제어 카드를 통합 프리앰프 슬라이더로 교체
- 가청 대역(`20 Hz ~ 16 kHz`) 기준 BRIR + PEQ/Squig FFT 합산 안전 기준선 및 빨간색 클리핑 경고 표시(탭하여 복원)
- 컨볼버 변경·해제 시 현재 프리앰프가 새 안전 마진선 이하이면 상승시키지 않고 그대로 유지
- 컨볼버 카드에 **임펄스 음량 감쇠 분석**(IEC 61672 A-가중 핑크 노이즈 적분, 영구 캐시 및 탭하여 재분석) 추가

### 3. 컨볼버 & LiveProg (`Dual-Bus 8ch PAE`)
- **`LiveProg → Convolver`** 실행 순서 토글(Level 1) 및 **4-Bus EEL2(`spl0..spl3`) + 8ch Dual True-Stereo 컨볼버**(Level 2) 지원
- 심볼 테이블 기반 `usesAuxBus` 판별, 8ch 폴백 복사, `pae_dual_bus_starter.eel` 기본 번들 포함
- 샘플레이트별 IR 매핑(최대 **384 kHz**), PAE 페어링 상태 표시, C/JNI 초기화·메모리 안전성 보강(`next_pow_2`, `pthread_once`, OOB/누수 수정, `LoadedLiveprogKey` 캐시, stdout 뮤텍스 보호)
- 컨볼버·LiveProg(EEL2/STFT)·오디오 파이프라인 성능 및 스레드 안전성 최적화
- `app/src/main/cpp/libjamesdsp` 서브모듈을 메인 저장소로 벤더링(단일 저장소 빌드)

### 4. UI, 앱 필터 및 문서
- 핵심 4카드(`출력 제어`, `PEQ`, `컨볼버`, `LiveProg`) 상단 고정 및 나머지 효과 `더보기` 접기
- **`이 앱 제외(Skip)`** / **`이 앱만 사용(Only)`** 목록 완전 분리(Room DB v2 `allowed_apps` 테이블, 독립 옵저버, 백업·복원 분리)
- 앱 다중 선택, 오프셋 인지 슬라이더 스텝(`BigDecimal`), LiveProg 컴파일 오류 스낵바 개선
- Android 12+ 스플래시, Android 15 온보딩 인셋 대응, 내장 빠른 가이드(`?`), 정보/릴리즈 링크 정리 및 한국어 번역 보완

---

## 다운로드

- **[최신 릴리즈 (`arm64-v8a` APK)](https://github.com/star123456789k/RootlessJamesDSP/releases)**

> 원작 Google Play / F-Droid 버전과 서명 키가 다릅니다. 서명 충돌 시 기존 앱을 제거한 뒤 설치하세요.

---

## 크레딧 및 라이선스

- **기반 프로젝트:** [timschneeb/RootlessJamesDSP](https://github.com/timschneeb/RootlessJamesDSP) · [evoeram/Loundess-PEQ-RootlessJamesDSP](https://github.com/evoeram/Loundess-PEQ-RootlessJamesDSP) · [james34602/JamesDSPManager](https://github.com/james34602/JamesDSPManager)
- **라이선스:** [GNU General Public License v3](LICENSE)
