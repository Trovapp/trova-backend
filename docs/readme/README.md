# README 그림 원본

| 파일 | 내용 |
|---|---|
| `banner.html` → `banner.png` | 맨 위 소개 그림. 휴대폰 틀 안 화면은 `screens/video-places.png`, `screens/itinerary.png` |
| `architecture.html` → `architecture.png` | 인프라 그림 |
| `screens/` | 앱 화면 캡처(iOS 시뮬레이터). 원본을 절반 크기로 줄이고, 함께하는 사람 이니셜은 단색 원으로 가렸다. `home.png`의 썸네일과 여행 제목은 공개된 유튜브 영상의 것을 그대로 보여 준다 |
| `icons/` | [Simple Icons](https://github.com/simple-icons/simple-icons) 13.21.0 태그의 SVG 그대로(CC0 1.0). 아이콘 파일은 CC0이지만 로고와 상표는 각 상표권자 소유다 |

HTML을 고친 뒤 헤드리스 Chrome으로 PNG를 다시 만든다. 이 폴더에서 실행한다.

```bash
"/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" --headless=new --disable-gpu --hide-scrollbars \
  --allow-file-access-from-files --force-device-scale-factor=1.25 --window-size=1600,900 \
  --virtual-time-budget=3000 --screenshot=architecture.png architecture.html

"/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" --headless=new --disable-gpu --hide-scrollbars \
  --allow-file-access-from-files --force-device-scale-factor=2 --window-size=1000,500 \
  --virtual-time-budget=3000 --screenshot=banner.png banner.html
```

Chrome이 끝나지 않고 남는 일이 있어서, 실행할 때 제한 시간을 둔다. 글꼴은 맥 기본 한글 글꼴(Apple SD Gothic Neo)이다.
