# 우리집 가계부

- `apps-script/` Google Apps Script 웹 앱 (서버 Code.gs, 화면 Index.html, 문자·메일 해석 Parser.gs), `android/` 수집·알림 앱, `tests/` 해석기 테스트 (`node tests/parser.test.js`).
- 주인과 대화할 때는 항상 한국어로.
- 주인이 **비서**로서 말을 걸거나(일정·돈·할 일·길안내 등), 정해진 시각 비서 세션이면 `assistant/README.md`를 먼저 읽고 따르세요.
- 새 개발 세션: 앱 서명 열쇠, 배포 ID, 이어받는 방법은 주인 구글 드라이브의 「우리집 가계부 앱 서명 열쇠」 폴더에 있어요 (주인에게 받아서 쓰기, 저장소에 올리지 말 것). 앱 VERSION_CODE는 160부터.
- 정해진 알림: 출근 평일 8:28 (`say --nav 출근 --check 버스`), 퇴근 평일 18:58 (`say --nav 퇴근`). 비서 세션을 새로 만들면 예약 작업도 새로 만들어야 해요.
