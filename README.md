# PleShere

Quick Share 호환 파일 공유 앱입니다. Google Play 서비스의 Quick Share를 쓸 수 없는 Android 기기(예: 중국 내수 ROM)에서도 주변 Android 기기·Windows PC와 파일을 주고받을 수 있습니다.

*A Quick Share–compatible file sharing app for Android devices that can't run the built-in Quick Share (for example, phones on China-market ROMs without Google services).*

## 기능

- **받기** — 다른 기기의 Quick Share 목록에 이 기기가 표시되고, 수락하면 `다운로드/PleShere`에 저장됩니다.
- **보내기** — 앱 화면의 레이더에서 기기를 누르거나, 다른 앱의 공유 메뉴에서 "PleShere로 보내기"를 고릅니다.
- **같은 Wi-Fi 없이도 전송** — 같은 네트워크에 있으면 Wi-Fi로, 아니면 Bluetooth LE(L2CAP)로 연결합니다.
- **공유할 대상 설정** — 공유받지 않음 / 내 기기 / 연락처 / 모든 사람. 모든 사람은 10분·30분·1시간·직접 설정 또는 시간 제한 없음.
- **빠른 설정 타일** — 누르면 받기 켜기/끄기, 길게 누르면 공유할 대상 설정.
- 기기 이름 변경, 전송·수신 효과음, Material You 색상, 다크 모드.
- 한국어, English, 日本語, 简体中文 (시스템 언어를 따름).

## 요구 사항

- Android 14 (API 34) 이상
- Bluetooth LE. 다른 네트워크에 있는 기기와 주고받으려면 Bluetooth를 켜야 합니다.

## 빌드

Gradle 없이 Android SDK build-tools와 JDK만으로 빌드합니다 (Windows PowerShell).

1. Android Studio 설치 (내장 JDK 사용). SDK Manager에서 **Android 36 플랫폼**과 **build-tools 36.0.0**을 설치합니다.
2. 빌드:

   ```powershell
   powershell -ExecutionPolicy Bypass -File build.ps1
   ```

   결과물: `build/PleShere.apk`. `-Install`을 붙이면 연결된 기기에 `adb install`까지 합니다.

3. 문구를 바꿀 때는 `tools/strings.py` 표를 고친 뒤 다시 생성합니다:

   ```powershell
   python -I tools/strings.py src/app/res
   ```

`build.ps1`은 Android 디버그 키(`%USERPROFILE%\.android\debug.keystore`)로 서명합니다. 배포용 APK는 직접 만든 키로 서명하세요.

## 구조

```
src/core/   프로토콜 (플랫폼 독립 Java)
  Connection, Crypto, Frames, Pb     UKEY2 핸드셰이크, 암호화 채널, 프레임, protobuf
  InboundSession, OutboundSession    받기 / 보내기 흐름
  BleFormats, BleAdvert, BleSocket   BLE 광고 형식, L2CAP 소켓
  Endpoint, Chime                    기기 정보, 효과음 합성
src/app/    Android 앱
  ReceiveService                     포그라운드 서비스: mDNS·BLE 광고, 받기
  NearbyDevices, SendFlow            주변 기기 찾기, 보내기
  MainActivity, RadarView, ...       화면
tools/strings.py                     4개 언어 문자열 생성기
```

## 한계

- Bluetooth 전송은 Wi-Fi보다 훨씬 느립니다. 큰 파일은 같은 Wi-Fi에서 보내는 것을 권장합니다 (Wi-Fi Direct 전환은 아직 없음).
- BLE GATT 슬롯으로만 자신을 알리는 일부 기기는 목록에 나타나지 않을 수 있습니다.
- iPhone(AirDrop)과는 호환되지 않습니다.

## 고지

이 프로젝트는 Google, Samsung 또는 그 밖의 어떤 회사와도 관련이 없으며 공식 승인을 받지 않았습니다. "Quick Share"는 해당 소유자의 상표이며, 이 앱은 상호 운용을 위해 공개된 프로토콜 분석을 바탕으로 독자적으로 구현되었습니다.
