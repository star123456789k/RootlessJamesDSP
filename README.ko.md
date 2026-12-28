<h1 align="center">
  <img alt="Icon" width="75" src="img/icons/web/icon-192.png">
  <br>
  RootlessJamesDSP (Anti-Stutter &amp; PAE Fork)
  <br>
</h1>

<h4 align="center">끊김 방지 루트리스 파이프라인 · 통합 Auto-Preamp · Dual-Bus 8ch PAE 컨볼버 · 타임 도메인 PEQ · 라우드니스 보정 · 음성 분리(ONNX)를 갖춘 Android 시스템 오디오 DSP</h4>

<p align="center">
  <a href="README.md">English</a> | <strong>한국어</strong>
</p>

<p align="center">
  <a href="https://github.com/star123456789k/RootlessJamesDSP/releases">
    <img alt="GitHub release" src="https://img.shields.io/github/v/release/star123456789k/RootlessJamesDSP?include_prereleases&label=latest%20release">
  </a>
  <a href="https://github.com/star123456789k/RootlessJamesDSP/releases">
    <img alt="Downloads" src="https://img.shields.io/github/downloads/star123456789k/RootlessJamesDSP/latest/total?label=downloads%20(latest)">
  </a>
  <a href="LICENSE">
    <img alt="License" src="https://img.shields.io/github/license/star123456789k/RootlessJamesDSP">
  </a>
  <a href="https://github.com/star123456789k/RootlessJamesDSP/actions/workflows/build.yml">
    <img alt="Build" src="https://img.shields.io/github/actions/workflow/status/star123456789k/RootlessJamesDSP/build.yml?branch=master">
  </a>
</p>

<p align="center">
  <a href="#이-포크의-주요-개선-사항">포크 개선 사항</a> •
  <a href="#빠른-시작-및-권한-설정">빠른 시작</a> •
  <a href="#처리-모드-비교">처리 모드</a> •
  <a href="#8ch-dual-bus-pae-세팅-가이드">8ch PAE 가이드</a> •
  <a href="#다운로드-및-빌드">다운로드/빌드</a> •
  <a href="#제한사항">제한사항</a> •
  <a href="#크레딧-및-라이선스">크레딧</a>
</p>

<p align="center">
  <img alt="PEQ" width="200" src="img/PEQ.jpg">
  <img alt="Loudness" width="200" src="img/loudness.jpg">
  <img alt="Voice Isolation" width="200" src="img/VoiceIsolation.jpg">
  <img alt="Audio Mode Onboarding" width="200" src="img/AudioMode.jpg">
</p>

---

## 개요

이 저장소는 [timschneeb/RootlessJamesDSP](https://github.com/timschneeb/RootlessJamesDSP) 및 [evoeram/Loundess-PEQ-RootlessJamesDSP](https://github.com/evoeram/Loundess-PEQ-RootlessJamesDSP)를 기반으로 **루트리스(Rootless) 환경의 안정성(Anti-Stutter), 클리핑 없는 Auto-Preamp, 8ch Dual-Bus PAE 컨볼버/LiveProg 워크플로우, 한국어 UX**를 집중 개선한 포크입니다.

### 요구 사항

| 항목 | 최소 | 권장 |
|---|---|---|
| Android 버전 | 10 (API 29) | 12–15+ |
| Direct 모드 (EQ 전용) | 9 (API 28, DynamicsProcessing) | 12+ |
| 배포 아키텍처 (CI) | `arm64-v8a` | `arm64-v8a` |
| 루트리스 권한 설정 | Shizuku 또는 ADB | Shizuku (무선 디버깅) |

---

## 이 포크의 주요 개선 사항 (`star123456789k`)

### 1. Anti-Stutter 루트리스 오디오 파이프라인
- **2-스레드 직접 링 버퍼 + 제로카피 JNI DSP**: 루프백 캡처/출력 경로의 할당과 지터를 줄이고, `-O3` + ARM NEON 최적화로 CPU 부하를 낮췄습니다.
- **ADPF 힌트 세션 & 블루투스 안정화**: AudioTrack 프리필, 4배 AudioRecord 버퍼, BT 샘플레이트 고정, 무음 게이트 연동 WakeLock으로 블루투스/USB 환경의 끊김을 완화합니다.
- **TPDF 디더 PCM16 출력**: 16-bit 출력 시 양자화 왜곡을 줄입니다.
- **Android 14+ 전체 화면 캡처 고정**: 단일 앱 공유로 인해 다른 앱이 무음(-75 dB) 처리되는 문제를 막기 위해 `MediaProjectionConfig.createConfigForDefaultDisplay()`로 고정했습니다.
- **기기 프로필 OFF 대기 모드**: 기기 프로필이 활성 상태이고 현재 출력 장치가 선택되지 않았으면 MediaProjection을 획득하지 않고 대기합니다.

### 2. 리미터 제거 + 통합 Auto-Preamp & IR 음량 분석
- 투명한 다이내믹스를 위해 기존 리미터를 제거하고 **Unified Auto-Preamp**으로 통합했습니다.
- 활성화된 **PEQ + 컨볼버 IR의 가청 대역 FFT 헤드룸**을 계산해 상단 출력 제어 카드에 **안전 기준선**을 표시합니다.
- 프리앰프가 기준선을 넘으면 슬라이더가 빨간색 경고 상태로 전환되며, 경고 문구를 탭하면 즉시 기준선으로 복원됩니다.
- **IR 전환 보호**: 컨볼버 IR을 바꿀 때 더 낮은 프리앰프를 유지해 갑작스러운 음량 급등을 방지합니다.
- **IR 음량 분석**: 컨볼버 카드에서 현재 IR 파일의 예상 체감 음량 감쇠치를 바로 확인할 수 있습니다.

### 3. 컨볼버 & LiveProg (`8ch Dual-Bus PAE`) 강화
- **Dual-Bus 8ch PAE + `LiveProg → Convolver` 처리 순서 토글**: 8채널 BRIR WAV/FLAC과 PAE `.eel` 스크립트를 페어링해 실행할 수 있으며, 컨볼버 카드에 **페어링 상태(`PAE: Active` / 불일치 경고)**를 표시합니다.
- **샘플레이트별 IR 매핑 (최대 384 kHz)**: 출력 샘플레이트마다 서로 다른 IR 파일을 자동 전환할 수 있습니다.
- **안정성 하드닝**: 컨볼버 파티션(`next_pow_2`)·초기화 안전성, 오프셋 인지 슬라이더 스텝(`BigDecimal`), `LiveProg` 컴파일 오류 상세 스낵바, `LoadedLiveprogKey` 캐시 및 stdout 뮤텍스 보호를 적용했습니다.

### 4. UI / UX 및 필터링 개선
- **핵심 4카드 상단 고정 + 더보기**: `출력 제어`, `PEQ`, `컨볼버`, `LiveProg`를 상단에 고정하고 나머지 DSP 효과는 접이식 `더보기` 카드로 정리했습니다.
- **`Skip` / `Only` 앱 목록 완전 분리**: Room DB v2 마이그레이션으로 제외 목록과 허용 목록을 별도 테이블에 저장하며, 탭 전환 시 서로 섞이거나 지워지지 않습니다.
- **인앱 빠른 가이드 & 온보딩 폴리싱**: 하단 메뉴(`?`) 및 `설정 → 문제 해결 → 설명서`에서 빠른 가이드를 열 수 있으며, Android 12+ 스플래시, Android 15 온보딩 인셋 대응, 단계 표시(`1 / 7`), 핵심 한국어 번역 보완, 원작자 Crowdin 배너 제거를 적용했습니다.

### 상위 포크(`evoeram`)에서 이어받은 주요 기능
- 타임 도메인 **RBJ Biquad PEQ** (최대 64밴드, L+R / L / R 채널 라우팅)
- **라우드니스 보정** (Classic & ISO 226:2023 29밴드, 마이크/수동 SPL 보정)
- **음성 분리 / 보컬 감소** (ONNX Runtime: GTCRN / DeepFilterNet3 / DPDFNet2 / DPDFNet8)
- **MEOW** (Farina 로그 스윕 측정 & Auto-EQ), **Squig Live** (SquigLink DB 연동)
- **Harmonic / Sub-Harmonic Expander**, **NOS R2R 시뮬레이터**, **Smooth Volume**, **기기별 프리셋**, **GraphEQ 가져오기/내보내기 & PEQ 변환**

---

## 빠른 시작 및 권한 설정

1. **Shizuku 사용 (권장)**
   - Google Play에서 **Shizuku**를 설치하고 무선 디버깅으로 서버를 시작합니다.
   - 앱의 온보딩 마법사에서 Shizuku 접근을 허용하면 `DUMP` 및 `PROJECT_MEDIA` 권한이 자동으로 설정됩니다.
2. **ADB 수동 설정**
   ```bash
   adb shell pm grant me.timschneeberger.rootlessjamesdsp android.permission.DUMP
   adb shell appops set me.timschneeberger.rootlessjamesdsp PROJECT_MEDIA allow
   # (선택) 기기 프로필 오버레이 / 자동 시작용
   adb shell appops set me.timschneeberger.rootlessjamesdsp SYSTEM_ALERT_WINDOW allow
   ```
3. **Android 15+ 참고**: 알림 내용이 화면 공유 보안 기능으로 가려지는 경우, 개발자 옵션에서 **화면 공유 보호 사용 안 함(Disable screen share protections)**을 활성화하세요.
4. **앱 내 안내**: 메인 화면 왼쪽 하단 `?` 버튼을 누르면 설정 체크리스트, Auto-Preamp, 8ch PAE 가이드를 언제든 다시 볼 수 있습니다.

---

## 처리 모드 비교

| 모드 | 기술 | 지연 시간 | 사용 가능 DSP | 추천 용도 |
|---|---|---|---|---|
| **Low-latency (권장)** | 최적화된 캡처 루프 | ~20–80 ms | 전체 JamesDSP 엔진 | 일상 음악, 영상, 게임 |
| **Standard** | 대형 버퍼 캡처 루프 | ~150–170 ms | 전체 JamesDSP 엔진 | 저사양 기기, 안정성 최우선 |
| **Direct** | `DynamicsProcessing` API | ~10–170 ms | GraphicEQ + PEQ만 | 캡처 없이 EQ만 필요한 영상 앱 |

---

## 8ch Dual-Bus PAE 세팅 가이드

1. **신호 흐름**
   - 기본: `PEQ → Convolver / LiveProg → Unified Auto-Preamp`
   - PAE 모드: `PEQ → LiveProg → Convolver → Unified Auto-Preamp`
2. **설정 방법**
   - **Convolver** 카드에서 8채널 Dual-Bus PAE BRIR(`.wav` / `.flac`)을 선택합니다.
   - **LiveProg** 카드에서 대응되는 PAE `.eel` 스크립트를 선택하고 **`LiveProg → Convolver`** 스위치를 켭니다.
   - **Convolver** 카드에 `PAE: Active` 상태가 표시되는지 확인합니다.
   - 출력 제어 카드에서 **안전 기준선(Safe baseline)** 이하로 프리앰프가 유지되는지 확인합니다.

---

## 다운로드 및 빌드

### 미리 빌드된 APK
- 👉 **[최신 릴리즈 다운로드](https://github.com/star123456789k/RootlessJamesDSP/releases)**
- GitHub Actions가 `arm64-v8a` Rootless APK(`RootlessJamesDSP-v...`)를 자동 빌드합니다.
- 이 포크는 원작 Google Play / F-Droid 버전과 **다른 서명 키**를 사용합니다. 서명 충돌이 발생하면 기존 버전을 제거한 뒤 설치하세요.

### 직접 빌드
```bash
git clone --recurse-submodules https://github.com/star123456789k/RootlessJamesDSP.git
cd RootlessJamesDSP

# Rootless arm64-v8a preview 빌드
gradle assembleRootlessFullPreview -PabiFilter=arm64-v8a -x uploadCrashlyticsSymbolFileRootlessFullRelease
```

---

## 제한사항

- 내부 오디오 캡처를 차단하는 앱(예: 기본 Spotify, Chrome 등)은 루트리스 모드에서 처리되지 않습니다.
- 다른 `DynamicsProcessing` 기반 EQ 앱과 동시에 사용하면 충돌할 수 있습니다.
- 하드웨어 가속(fast track) 재생으로 음이 중복되거나 끊기는 앱은 `이 앱 제외` 목록에 추가하세요.
- 자세한 사항은 앱 내 `빠른 가이드 → 기술적 한계 보기` 또는 [README.md](README.md#limitations)를 참고하세요.

---

## 크레딧 및 라이선스

- **Anti-Stutter / Auto-Preamp / 8ch PAE 포크**: [star123456789k](https://github.com/star123456789k/RootlessJamesDSP)
- **PEQ 캐스케이드 / 라우드니스 / 측정 / Voice Isolation 포크**: [evoeram](https://github.com/evoeram/Loundess-PEQ-RootlessJamesDSP)
- **원본 RootlessJamesDSP**: [Tim Schneeberger (@timschneeb)](https://github.com/timschneeb/RootlessJamesDSP)
- **원본 JamesDSP / libjamesdsp**: [James Fung (@james34602)](https://github.com/james34602)
- **라이선스**: [GNU General Public License v3](LICENSE)
