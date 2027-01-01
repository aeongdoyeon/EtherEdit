#!/data/data/com.termux/files/usr/bin/bash
# 폰 안에서 모찌(Claude Code) 돌리기: Termux + Ubuntu + Anthropic 공식 설치
set -e
echo "1/4 필요한 것 받는 중"
export DEBIAN_FRONTEND=noninteractive
pkg update -y -o Dpkg::Options::=--force-confold
pkg install -y -o Dpkg::Options::=--force-confold proot-distro tmux curl
echo "2/4 우분투 까는 중 (몇 분 걸려요)"
proot-distro login ubuntu -- true 2>/dev/null || proot-distro install ubuntu
cat > "$HOME/.mochi-inner.sh" <<'INNER'
set -e
export DEBIAN_FRONTEND=noninteractive HOME=/root
command -v curl >/dev/null && command -v git >/dev/null && command -v rg >/dev/null || { apt-get update -qq && apt-get install -y -qq curl ca-certificates git ripgrep >/dev/null; }
[ -x /root/.local/bin/claude ] || curl -fsSL https://claude.ai/install.sh | bash
curl -fsS -m 10 http://127.0.0.1:@PORT@/conf/@TOKEN@ -o /tmp/mochi-conf.sh && bash /tmp/mochi-conf.sh
INNER
echo "3/4 Claude 까는 중"
proot-distro login ubuntu -- bash -c "$(cat "$HOME/.mochi-inner.sh")"
rm -f "$HOME/.mochi-inner.sh" m.sh
cat > "$PREFIX/bin/mochi" <<'M'
#!/data/data/com.termux/files/usr/bin/bash
# 켜져 있으면 그 대화로, 아니면 앱에서 새 규칙을 받아 새로 켬
termux-wake-lock 2>/dev/null
if ! tmux has-session -t mochi 2>/dev/null; then
  echo "모찌 깨우는 중..."
  proot-distro login ubuntu -- bash -c 'curl -fsS -m 5 http://127.0.0.1:@PORT@/conf/@TOKEN@ -o /tmp/mochi-conf.sh && bash /tmp/mochi-conf.sh' || echo "(가계부 앱에서 새 규칙을 못 받아서 쓰던 대로 켜요)"
fi
# ANDROID_ROOT가 있으면 Claude 2.1.347부터 폰(proot)에서 켜자마자 꺼짐 (oven-sh/bun 50912)
tmux new-session -A -s mochi "proot-distro login ubuntu -- bash -c 'cd /root/mochi && exec env -u ANDROID_ROOT /root/.local/bin/claude --remote-control 폰모찌'"
termux-wake-unlock 2>/dev/null
M
chmod 700 "$PREFIX/bin/mochi"
echo "4/4 폰 연결 확인"
proot-distro login ubuntu -- bash -c "phone screen | head -3; ledger | head -3"
tmux kill-session -t mochi 2>/dev/null || true
echo; echo "다 됐어요. 이제 mochi 라고 치면 시작해요."
