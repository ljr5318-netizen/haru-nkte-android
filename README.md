# 하루노트 (Android)

캘린더 · 메모 · 루틴을 한 앱에서 관리하는 개인용 안드로이드 앱입니다.
홈 화면 **하루노트 오늘 요약** 위젯도 포함되어 있어요.

## APK 자동 빌드 (GitHub Actions)

1. 이 저장소의 **Actions** 탭으로 이동합니다.
2. **Build Android APK** 워크플로우가 `main` 브랜치 푸시 시 자동으로 실행됩니다.
3. 빌드가 완료되면 실행 항목 하단의 **Artifacts → `haru-note-apk`**를 내려받아 압축을 풀고 `app-debug.apk`를 안드로이드 폰에 설치합니다.
