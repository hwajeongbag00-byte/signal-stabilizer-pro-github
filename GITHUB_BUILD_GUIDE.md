# GitHub 빌드 · APK 릴리스 · GitHub Pages 가이드

이 패키지는 GitHub 저장소에 올리기만 하면 **PC나 Android Studio 없이 클라우드에서 APK 빌드 및 PWA 배포**가 완료되도록 구성되어 있습니다.

---

## 1. Termux에서 GitHub로 푸시해 APK 받기
1. GitHub에서 새 저장소를 만들고 **Personal Access Token(classic: repo, workflow 권한)**을 준비합니다.
2. Termux에서 아래 명령을 실행합니다.
```bash
pkg update && pkg install -y git unzip
termux-setup-storage

mkdir -p ~/signal-github && cd ~/signal-github
unzip -o ~/storage/downloads/signal-stabilizer-pro-github.zip

git init
git branch -M main
git add .
git commit -m "feat: signal stabilizer pro"
git remote add origin https://github.com/<내계정>/<저장소이름>.git
git push -u origin main
```
3. GitHub 저장소 **Actions → Build Android APK & Release** 완료 후 하단 Artifacts에서 `signal-stabilizer-pro-apk`를 내려받아 설치합니다.
4. `v1.0.0` 같은 태그를 푸시(`git tag v1.0.0 && git push origin v1.0.0`)하면 **Releases** 탭에도 `app-debug.apk`가 자동 첨부됩니다.

---

## 2. GitHub Web(브라우저)에서 직접 업로드하는 경우
- PC 또는 모바일 브라우저에서 ZIP을 압축 해제한 뒤, 숨김 파일(`.github/`, `.gitignore`, `.gitattributes`)을 포함해 저장소 루트에 업로드하거나 `Actions` 탭에서 **Build Android APK & Release** → **Run workflow**를 실행하세요.

---

## 3. GitHub Pages로 웹앱/PWA 호스팅하기
1. 저장소 **Settings → Pages → Source**를 **GitHub Actions**로 설정합니다.
2. `main` 푸시 또는 **Actions → Deploy PWA to GitHub Pages → Run workflow** 실행 시 `www/`가 즉시 HTTPS 웹앱으로 배포됩니다.

---

## 4. 강화된 신호 유지·증폭 & 모바일 보호 특징
- **병렬 헤징 & 4주기 선제 가드**: Wi-Fi 초강력+즉시듀얼 시 `0~12ms` 병렬 듀얼 레이스, 급등 감지 시 4주기 동안 50% 조기 헤징 및 Top-3 Origin Preconnect를 적용합니다.
- **네이티브 HTTP keep-alive 3노드 인계**: WebView가 절전 회수되어도 `KeepAliveForegroundService`가 `Connection: keep-alive` 소켓 재사용과 3노드(`gstatic`, `cp.cloudflare`, `connectivitycheck`) 자동 승계로 3.5초(Wi-Fi)/7.5초(셀룰러) 주기를 무중단 유지합니다.
- **모바일 데이터 SNS 보호**: LTE/5G에서는 `WifiLock`을 자동 해제하고, 주력 경로 정상 시 추가 웜업을 생략하며 지연 380ms 이상 정체 시에만 스톨 구조 헤징이 작동합니다.
