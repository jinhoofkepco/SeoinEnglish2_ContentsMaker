# 콘텐츠 만들기 (Seoin Content Maker)

SeoinEnglish 의 **마스터모드 - 콘텐츠 만들기**를 떼어낸 **독립 안드로이드 앱**입니다.
ChatGPT 웹뷰를 자동 구동해 단어만화(`story_comic`) / 지문(`passage_read`) 단원 JSON 과
격자 그림(`grid.png`)을 만들고, 결과를 **Downloads** 로 내보내 태블릿(본가 앱)으로 옮깁니다.

## 설계 원칙 (요구사항 반영)

**웹뷰 동작은 전부 webviewtest(WebView Test Bed) 기준으로 이식**했습니다
(`buildSnapshotJs`/`buildAttachTargetJs`/`buildUploadMenuTargetJs`/`buildPromptInjectionJs`/
`buildSendJs` + attach 흐름). `AuthoringWebGateway` 한 곳에 모여 있습니다.

1. **웹뷰는 단 1개, 한 번 만들면 파괴/재생성하지 않음** — `setSupportMultipleWindows(false)`
   + `onCreateWindow` 차단 + `window.open` 가드. 단계마다 새 채팅/리로드 없이 **한 대화에
   계속 이어** 보냅니다(렌더러가 실제로 죽었을 때만 1회 복구).
2. **사진은 네이티브 파일 선택기로 5장씩 한 번에** 첨부 — 무장한 URI 들을
   `onShowFileChooser` 가 그대로 전달(webviewtest autoUpload 방식). + 버튼/사진 메뉴는
   좌표를 찾아 네이티브 탭.
3. **늘어나는 DOM 대응** — webviewtest 의 `window.__androidWtbTurns` 컨테이너를 캐시하고
   마지막 자식부터 역순으로 내려가 **최신 turn 만** 읽어 응답/JSON 을 가져옵니다.
   전체 `querySelectorAll` 재스캔을 피합니다.
4. **가볍고 안정적** — webviewtest 의 검증 설정(`offscreenPreRaster`, 렌더러 우선순위,
   `mixedContentMode`, 서드파티 쿠키)을 적용. Hilt/멀티모듈/플레이어 의존 제거(단일 모듈).
5. **전달** — 저장 시 작업본(`filesDir/books/<bookId>`)을 그대로
   `Downloads/SeoinContent/books/<bookId>/...` 구조로 내보냅니다. 태블릿의 본가 앱
   `filesDir` 위에 풀면 바로 인식됩니다.

## 출력 구조 (본가와 1:1 동일)

```
Download/SeoinContent/books/<bookId>/book.json              # 매니페스트
Download/SeoinContent/books/<bookId>/units/<unitId>.json    # 단원
Download/SeoinContent/books/<bookId>/images/<unitId>/grid.png
```

## 사용 흐름

1. 책 이름 / 단원 이름 / 단원 ID 입력.
2. **단어사진/지문사진** 선택(누적 가능) 또는 **소스 텍스트** 입력.
3. `전체자동` 또는 단계별(`문장`→`지문저장` / `단어`→`만화JSON`→`그림`→`그림저장`).
   - 첫 실행 시 아래 ChatGPT 창에서 **로그인**이 필요합니다(쿠키 유지됨).
4. 저장하면 자동으로 Downloads 로 내보냅니다. `내보내기` 버튼으로 수동 재내보내기 가능.
5. 수동 경로: ChatGPT 에서 받은 `.json`/그림을 `JSON가져오기`/`그림가져오기`로 반영.

## 빌드 (Windows / Android Studio)

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat :app:assembleDebug --console=plain
# 설치
.\gradlew.bat :app:installDebug --console=plain
```

- Android Studio 에서 폴더를 열면 `local.properties`(SDK 경로)가 자동 생성됩니다.
- 빌드 버전은 본가 SeoinEnglish2 와 동일하게 맞췄습니다:
  Gradle 9.4.1 / AGP 9.2.1 / Kotlin 2.2.10 / compileSdk 37 / minSdk 26.

## 주의

- 이 앱은 화면(`addJavascriptInterface` 브릿지)을 그대로 사용합니다. 개인 ChatGPT
  계정으로 로그인해 사용하세요.
- 응답 생성은 시간이 걸립니다. 진행 상태는 상단 상태 텍스트로 표시됩니다.
