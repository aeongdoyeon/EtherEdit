#!/usr/bin/env node
// 비서(구독 Claude 클라우드 세션)가 가계부를 보는 도구.
// 환경 변수: LEDGER_URL (가계부 웹 앱 /exec 주소), LEDGER_TOKEN (앱 설정 「비서 연결 토큰」)
// 사용: node assistant/ledger.mjs <명령> [인자...]   — 명령 목록은 맨 아래 help
import fs from 'node:fs'; import os from 'node:os'; import path from 'node:path'; import crypto from 'node:crypto';
// 연결 정보: 환경 변수, 없으면 `pair`로 받아 둔 ~/.ledger-assist.json
const CFG = path.join(os.homedir(), '.ledger-assist.json');
const saved = (() => { try { return JSON.parse(fs.readFileSync(CFG, 'utf8')); } catch { return {}; } })();
const URL_ = process.env.LEDGER_URL || saved.url, TOKEN = process.env.LEDGER_TOKEN || saved.token;
const [cmd0, ...args0] = process.argv.slice(2);
if (cmd0 === 'pair') {   // pair <가계부 /exec 주소> : 도연님이 앱 비서 탭에서 「연결 허용」을 누르면 연결됨
  const url = args0[0] || URL_; if (!url) { console.error('pair <가계부 /exec 주소>'); process.exit(2); }
  // 이미 보낸 요청이 있으면 그 코드로 계속 기다림 (세션이 잠들었다 깨도 허용 누른 게 이어짐)
  const PEND = CFG.replace(/\.json$/, '-pending.json');
  const post = async body => (await fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body), redirect: 'follow' })).json();
  let code = (() => { try { const p = JSON.parse(fs.readFileSync(PEND, 'utf8')); return p.url === url ? p.code : null; } catch { return null; } })();
  const done = t => { fs.writeFileSync(CFG, JSON.stringify({ url, token: t }), { mode: 0o600 }); try { fs.unlinkSync(PEND); } catch {} console.log('연결됐어요'); process.exit(0); };
  if (code) { const p = await post({ pair: 'poll', code }).catch(() => ({})); if (p.token) done(p.token); if (p.error) code = null; }
  if (!code) {
    code = crypto.randomBytes(16).toString('hex');
    const r = await post({ pair: 'req', code });
    if (!r.ok) { console.error('요청 실패: ' + r.error); process.exit(1); }
    fs.writeFileSync(PEND, JSON.stringify({ url, code }), { mode: 0o600 });
  }
  console.log('연결 코드 ' + code.slice(-4).toUpperCase() + ' — 가계부 앱 비서 탭에 「연결 허용」이 떠 있어요 (7일 동안 유효). 누를 때까지 기다려요');
  for (let i = 0; ; i++) {
    const p = await post({ pair: 'poll', code }).catch(() => ({}));
    if (p.token) done(p.token);
    if (p.error === 'expired' || p.error === 'bad code') { try { fs.unlinkSync(PEND); } catch {} console.error('요청이 없어졌어요. 다시 pair 하세요'); process.exit(1); }
    await new Promise(res => setTimeout(res, 10000));
  }
}
if (!URL_ || !TOKEN) { console.error('아직 연결 안 됨: node assistant/ledger.mjs pair <가계부 /exec 주소> 를 실행하고 도연님께 앱에서 「연결 허용」을 눌러 달라고 하세요.'); process.exit(2); }

// 첨부 표시: [사진 이름 (image/jpeg 320KB) → file <id>]
const att = m => m.act && m.act.type === 'file' ? ` [첨부 ${m.act.name} (${m.act.mime}, ${Math.round((m.act.size || 0) / 1024)}KB${m.act.src ? ', ' + m.act.src : ''}) → node assistant/ledger.mjs file ${m.act.id}]` : '';
const line = x => fmt(x.at) + ' | ' + (x.t || '') + att(x);
// 서버가 가끔 응답 없이 멈춤 → 10초에 끊고 다시 (say는 실제로 들어갔는지 먼저 보고, 두 번 들어가지 않게)
async function api1(cmd, args, ms = 25000) {
  const r = await fetch(URL_, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ at: TOKEN, cmd, args }), redirect: 'follow', signal: AbortSignal.timeout(ms) });
  const j = await r.json().catch(() => ({ ok: false, error: 'HTTP ' + r.status }));
  if (!j.ok) throw Object.assign(new Error(j.error || 'failed'), { server: true });
  return j.result;
}
const RETRY = new Set(['say', 'status', 'load', 'inbox', 'msgs', 'memory', 'box', 'msgsearch', 'calendar', 'file', 'phone', 'activity', 'usage']);   // 읽기 + 중복 확인하는 say + 덮어쓰는 status
async function api(cmd, ...args) {
  for (let i = 0; ; i++) {
    try { return await api1(cmd, args, cmd === 'load' || cmd === 'file' ? 60000 : !RETRY.has(cmd) || (cmd === 'say' && args[2]) ? 30000 : [10000, 15000, 25000][i]); }   // 보통 1~3초면 답함 → 10초 넘으면 멈춘 걸로 보고 바로 다시
    catch (e) {
      if (e.server || i >= 2 || !RETRY.has(cmd) || (cmd === 'say' && args[2])) throw e;   // 폰 조작·캘린더 같은 할 일이 붙은 say도 다시 안 보냄   // 쓰기 명령(add·keep·update·remember…)은 두 번 들어갈 수 있어 다시 안 보냄
      if (cmd === 'say') {   // 끊겼어도 이미 저장됐을 수 있음
        try { const m = await api1('msgs', [3]); if (m.some(x => x.r === 'a' && (x.t || '') === String(args[0] || '').slice(0, 4000) && Date.now() - x.at < 120000)) return; } catch (_) {}
      }
      console.error(`(서버 응답이 늦어서 다시 시도 ${i + 1})`);
    }
  }
}
// 주인이 가운뎃점(·)을 싫어해요 (AI 티) → 모찌가 쓰는 글에서 없앰
const noDot = t => t == null ? t : String(t).replace(/^([ \t]*)·\s*/gm, '$1- ').replace(/\s*·\s*/g, ', ');
const won = n => Math.round(n).toLocaleString('ko-KR') + '원';
const pad = n => String(n).padStart(2, '0');
const fmt = d => { d = new Date(d); return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`; };
const NOT_SPEND = new Set(['내부이동', '카드대금', '저축/투자', '저축인출']);
const opt = (a, k) => { const i = a.indexOf('--' + k); return i >= 0 ? a.splice(i, 2)[1] : undefined; };
const NAV = {   // 알림 「길안내 시작」 기본 단계 (nav set 으로 바꿈)
  // 도연님 출근 경로: 소사역 1호선 → 신도림 2호선 환승 → 역삼역 하차, 도보 (선릉역 + 강남07 버스 경로는 싫어함) → 도착을 역삼역으로, 「지하철」만 보기
  출근: 'open nmap://route/public?dlat=37.5006&dlng=127.0364&dname=역삼역&appname=com.ourhome.ledger; tap? 닫기; tap? 경로 재탐색; tap? 괜찮아요; tap? 지하철; tap? 바로 안내시작|안내시작',
  // 퇴근: 회사 → 강남07 버스 → 선릉역 → 지하철로 집 (지하철만 보기 하면 안 됨). 경로 목록에서 강남07이 든 경로를 고름
  // 지도가 예전에 보던 가게 화면으로 열리면 「길찾기」가 없음 → 보일 때까지 뒤로 (2026-12-30)
  퇴근: 'open com.nhn.android.nmap; tap? 닫기; backto 길찾기; open com.nhn.android.nmap; tap? 닫기; tap? 경로 재탐색; tap? 괜찮아요; tap 길찾기; tap 집; waitfor? 강남07|안내시작 6; tap? 강남07; tap? 바로 안내시작|안내시작',
};
const CHECK = {   // 알림에 붙는 「확인」 버튼: 폰이 단계를 하고 화면 글을 why와 함께 비서에게 보냄 → 비서가 한 줄로 답
  버스: { label: '🚌 147, 강남07 몇 분?', plan: 'open com.nhn.android.nmap; tap 이동; wait 1500; scroll down',
    why: '버스 도착 확인: 역삼역6번출구 147, 선릉역7번출구 강남07이 몇 분 남았는지 보고, 역삼과 선릉 중 어디서 내리면 되는지 한 줄로 답해 주세요',
    local: { find: ['147', '강남07'], at: ['역삼', '선릉'], title: '🚌' } },   // 폰이 화면에서 바로 읽어 알림 (못 읽으면 비서에게)
};
const PLACE = '거리뷰 상세 보기|네이버 예약|찾아가는길|영업시간|번째 경로';   // 앱 v173까지 쓰는 어림: 이 글이 보이면 뒤로 (v174부터는 to만 봄)
const parsePlan = plan => plan.split(';').map(x => x.trim()).filter(Boolean).flatMap(x => {
        const [v, ...r] = x.split(/\s+/); const rest = r.join(' ');
        if (v === 'waitfor' || v === 'waitfor?') { const m = rest.match(/^(.*\S)\s+(\d{1,2})$/); return { op: 'waitfor', text: m ? m[1] : rest, ...(m ? { ms: Math.min(+m[2], 30) * 1000 } : {}), ...(v === 'waitfor?' ? { opt: true } : {}) }; }   // 글이 보이면 바로 다음 (기본 8초)
        if (v === 'backto') return [0, 1, 2, 3, 4, 5].flatMap(k => [{ op: 'backif', text: PLACE, to: rest, ...(k ? { rep: k } : {}) }]);   // 이 글이 보일 때까지 뒤로. 새 앱은 첫 단계에서 다 하고 나머지는 바로 지나감
        if (v === 'back?') return { op: 'backif', text: rest };   // 이 글이 보이면 뒤로
        if (v === 'if') { const c = rest.indexOf(':'); if (c < 0) throw new Error('if 글: 단계'); return { op: 'if', text: rest.slice(0, c).trim(), step: parsePlan(rest.slice(c + 1))[0] }; }
        if (v === 'ask' || v === 'login') { const l = rest.split('|').map(z => z.trim()).filter(Boolean); return { op: 'ask', text: l[0] || '', choices: l.slice(1, 4), ...(v === 'login' ? { login: true } : {}) }; }   // 쓰던 앱 위에서 도연님께 묻기, 로그인 부탁
        if (v === 'open') return { op: 'open', app: rest };
        if (v === 'tap?') return { op: 'tap', text: rest, opt: true };   // 있으면 누르고, 없으면 그냥 넘어감 (확인 창 등)
        if (v === 'tap') { const m = rest.match(/^(\d+)\s*,\s*(\d+)$/); if (m) return { op: 'tap', x: +m[1], y: +m[2] }; const k = rest.match(/^#(\d+)$/); return k ? { op: 'tap', n: +k[1] } : { op: 'tap', text: rest }; }
        const spot = t => { const n = t.match(/^#(\d+)$/), c = t.match(/^(\d+)\s*,\s*(\d+)$/); return n ? { n: +n[1] } : c ? { x: +c[1], y: +c[2] } : { text: t }; };
        if (v === 'hold') return { op: 'hold', ...spot(rest) };   // 꾹 누르기
        if (v === 'swipe') return { op: 'swipe', dir: rest };   // left|right|up|down
        if (v === 'drag') { const l = rest.split('>').map(z => z.trim()).filter(Boolean); if (l.length < 2) throw new Error('drag A > B');   // 들렀다 가기: drag A > 990,500@1.5 > 500,400
          return { op: 'drag', pts: l.map(z => { const m = z.match(/^(.*\S)@(\d+(?:\.\d+)?)$/); return { ...spot(m ? m[1] : z), ...(m ? { hold: Math.round(+m[2] * 1000) } : {}) }; }) }; }
        if (v === 'find' || v === 'type') return { op: v, text: rest };
        if (v === 'scroll') return { op: 'scroll', dir: rest || 'down' };
        if (v === 'grab') return { op: 'grab', then: rest || '정리해 주세요' };
        if (v === 'wait') return { op: 'wait', ms: +rest || 1000 };
        if (v === 'share') return { op: 'share', text: rest === 'files' ? 'files' : 'text' };
        return { op: v };
});
let _data;
const load = async () => _data ||= await api('load');
const txLine = t => [t.id, fmt(t.date), t.who, t.merchant, t.type + ' ' + won(t.amount), t.category, t.account, t.memo || '', t.priv ? '개인' : ''].join(' | ');

const C = {
  async overview() {   // 브리핑용 한 번에 보기
    const d = await load(), now = new Date(), d0 = new Date(now); d0.setHours(0, 0, 0, 0);
    const d1 = new Date(d0.getTime() + 86400000);   // 미래 날짜 줄(결제 예정 등)은 오늘로 세지 않음
    const today = d.txs.filter(t => new Date(t.date) >= d0 && new Date(t.date) < d1 && t.type === '지출' && !NOT_SPEND.has(t.category));
    const m0 = new Date(now.getFullYear(), now.getMonth(), 1);
    const month = d.txs.filter(t => new Date(t.date) >= m0 && new Date(t.date) < d1 && t.type === '지출' && !NOT_SPEND.has(t.category));
    const byCat = {}; month.forEach(t => byCat[t.category] = (byCat[t.category] || 0) + t.amount);
    console.log(`# ${d.me}님 · 지금 ${fmt(now)}`);
    console.log(`오늘 지출 ${won(today.reduce((s, t) => s + t.amount, 0))} (${today.length}건): ` + today.map(t => t.merchant + ' ' + won(t.amount)).join(', '));
    console.log(`이번 달(1일부터) 지출 ${won(month.reduce((s, t) => s + t.amount, 0))}, 예산 ${d.budgets?.['전체'] ? won(d.budgets['전체']) : '없음'} — 결제주기 기준 정확한 값은 앱 홈 화면`);
    console.log('카테고리: ' + Object.entries(byCat).sort((a, b) => b[1] - a[1]).slice(0, 8).map(([k, v]) => k + ' ' + won(v)).join(', '));
    const uncat = month.filter(t => t.category === '미분류'); if (uncat.length) console.log(`미분류 ${uncat.length}건`);
    const soon = (d.notices || []).filter(n => { const dd = (new Date(n.dueDate) - d0) / 864e5; return dd >= -1 && dd <= 7; });
    if (soon.length) console.log('곧 나갈 돈(청구 알림): ' + soon.map(n => `${fmt(n.dueDate).slice(5, 10)} ${n.name} ${n.kind} ${won(n.amount)}`).join(', '));
    (d.subs || []).filter(s => s.status === '해지예정' || /인상/.test(s.note || '')).forEach(s => console.log(`구독 ${s.service}: ${s.status} ${s.note || ''}`));
    if (d.assist) console.log(`집 ${d.assist.home} · 회사 ${d.assist.work} · 출근 ${d.assist.workStart} 퇴근 ${d.assist.workEnd} · ${d.assist.mode === 'public' ? '대중교통' : d.assist.mode}`);
  },
  async search(a) {    // search <단어|금액 이상> [--limit 30] [--days 90]
    const d = await load(), lim = +(opt(a, 'limit') || 30), days = +(opt(a, 'days') || 3650), q = a.join(' ').toLowerCase();
    const since = Date.now() - days * 864e5, min = +((/(\d+)\s*원?\s*이상/.exec(q) || [])[1] || 0), words = q.replace(/\d+\s*원?\s*이상/, '').split(/\s+/).filter(Boolean);
    const hit = d.txs.filter(t => new Date(t.date) >= since && t.amount >= min && words.every(w => [t.merchant, t.category, t.account, t.memo, t.who, t.amount].join(' ').toLowerCase().includes(w)))
      .sort((x, y) => new Date(y.date) - new Date(x.date)).slice(0, lim);
    console.log(hit.map(txLine).join('\n') || '없음'); console.log('(id | 일시 | 누구 | 가게 | 구분 금액 | 카테고리 | 결제수단 | 메모 | 개인)');
  },
  async recent(a) { return C.search(['--limit', a[0] || '20']); },
  async month(a) {     // month 2026-11 : 그 달(1일~말일) 카테고리·가게별
    const d = await load(), [y, m] = (a[0] || '').split('-').map(Number), now = new Date();
    const from = new Date(y || now.getFullYear(), (m || now.getMonth() + 1) - 1, 1), to = new Date(from.getFullYear(), from.getMonth() + 1, 1);
    const list = d.txs.filter(t => { const x = new Date(t.date); return x >= from && x < to; });
    const sum = (f) => list.filter(f).reduce((s, t) => s + t.amount, 0);
    const by = (key) => { const o = {}; list.filter(t => t.type === '지출' && !NOT_SPEND.has(t.category)).forEach(t => o[t[key]] = (o[t[key]] || 0) + t.amount); return Object.entries(o).sort((a, b) => b[1] - a[1]); };
    console.log(`${from.getFullYear()}-${pad(from.getMonth() + 1)} 지출 ${won(sum(t => t.type === '지출' && !NOT_SPEND.has(t.category)))} · 수입 ${won(sum(t => t.type === '수입' && !NOT_SPEND.has(t.category)))}`);
    console.log('카테고리: ' + by('category').map(([k, v]) => k + ' ' + won(v)).join(', '));
    console.log('가게 TOP: ' + by('merchant').slice(0, 12).map(([k, v]) => k + ' ' + won(v)).join(', '));
  },
  async calendar() { const c = await api('calendar'); if (!c) return console.log('아직 폰에서 일정을 안 올렸어요 (가계부 앱을 한 번 열면 올라감)');
    console.log(`(폰에서 ${fmt(c.at)}에 올린 앞으로 3일 일정)`); c.events.forEach(e => console.log((e.allDay ? fmt(e.start).slice(0, 10) + ' 종일' : fmt(e.start) + '~' + fmt(e.end).slice(11)) + ' | ' + e.title + (e.location ? ' | ' + e.location : ''))); },
  async apps(a) { console.log(JSON.stringify(await api('phone', +(a[0] || 7)), null, 1)); },   // 앱별 사용 시간 (예전 이름 phone [일]도 됨)
  async activity(a) { (await api('activity', +(a[0] || 80))).forEach(e => console.log([e.t, e.app, e.a, e.x, e.s ? '화면: ' + String(e.s).slice(0, 150) : ''].filter(Boolean).join(' | '))); },
  async usage(a) { console.log(JSON.stringify(await api('usage', +(a[0] || 14)), null, 1)); },
  async memory() { (await api('memory')).forEach((m, i) => console.log(i + '. ' + m.x + ' (' + m.t + ')')); },
  async remember(a) { console.log('저장, 총 ' + await api('remember', a.join(' '))); },
  async forget(a) { console.log(await api('forget', a.join(' ')) + '개 지움'); },
  async msgs(a) { (await api('msgs', +(a[0] || 20))).forEach(m => console.log(fmt(m.at) + ' | ' + (m.r === 'u' ? '도연님' : '비서') + ' | ' + m.t.replace(/\n/g, ' / ') + att(m))); },
  async say(a) {       // say "메시지" [--link url] [--cal-title .. --cal-start "YYYY-MM-DD HH:mm" --cal-end .. --cal-location ..]
    // 상품, 장소 추천: --card "이름|링크|사진 URL|가격 등 한 줄" (여러 번). 링크 여러 개(--link 여러 번)도 카드로
    const cards = []; let cv;
    while ((cv = opt(a, 'card')) !== undefined) { const [title, url, img, sub] = String(cv).split('|').map(x => (x || '').trim()); if (url || title) cards.push({ title: noDot(title || url), url: url || '', img: img || '', sub: noDot(sub || '') }); }
    const cj = opt(a, 'cards');   // --cards '[{"title","price","note","url","image"}, …]'
    if (cj) { try { JSON.parse(cj).forEach(c => cards.push({ title: noDot(c.title || ''), url: c.url || '', img: c.image || c.img || '', sub: noDot(c.sub || [c.price, c.note].filter(Boolean).join(', ')) })); } catch (e) { return console.log('--cards JSON이 이상해요: ' + e.message); } }
    const links = []; while ((cv = opt(a, 'link')) !== undefined) links.push(cv);
    if (cards.length || links.length > 1) {
      links.forEach(l => { const [t, u] = l.includes('|') ? l.split('|').map(x => x.trim()) : ['', l]; let h = u; try { h = new URL(u).hostname.replace(/^www\./, ''); } catch {} cards.push({ title: noDot(t || h), url: u, img: '', sub: t ? h : '' }); });
      // 사진이 없으면 그 페이지의 대표 사진(og:image)을 찾아 붙임 (웹, 앱 둘 다 보이게)
      await Promise.all(cards.slice(0, 10).map(async c => {
        if (c.img || !/^https?:/.test(c.url)) return;
        try {
          const r = await fetch(c.url, { headers: { 'User-Agent': 'Mozilla/5.0 (Linux; Android 14) Mobile' }, signal: AbortSignal.timeout(6000) });
          const h = (await r.text()).slice(0, 400000);
          const m = h.match(/<meta[^>]+(?:property|name)=["'](?:og:image|twitter:image)["'][^>]*content=["']([^"']+)/i) || h.match(/<meta[^>]+content=["']([^"']+)["'][^>]*(?:property|name)=["'](?:og:image|twitter:image)["']/i);
          if (m) c.img = new URL(m[1].replace(/&amp;/g, '&'), c.url).toString();
        } catch {}
      }));
      await api('say', a.join(' '), '', { type: 'cards', items: cards.slice(0, 10) });
      return console.log(`보냈어요 (카드 ${Math.min(cards.length, 10)}개)`);
    }
    const nv = opt(a, 'nav');   // --nav 출근|퇴근 : 알림과 채팅에 「길안내 시작」 버튼 (누르면 폰이 바로 길안내)
    if (nv) {
      const cfg = JSON.parse(fs.readFileSync(CFG, 'utf8')), plan = (cfg.nav || {})[nv] || NAV[nv];
      if (!plan) return console.log('모르는 길안내: ' + nv + ' (nav list)');
      const more = []; let ck;
      while ((ck = opt(a, 'check')) !== undefined) { const c = (cfg.checks || {})[ck] || CHECK[ck]; if (c) more.push({ label: c.label, steps: parsePlan(c.plan), why: c.why, local: c.local }); }
      await api('say', a.join(' '), '', { type: 'nav', name: nv, steps: parsePlan(plan), more });
      return console.log(`보냈어요 (「길안내 시작」 버튼: ${nv})`);
    }
    const link = links[0] || '', ct = opt(a, 'cal-title'), cs = opt(a, 'cal-start'), ce = opt(a, 'cal-end'), cl = opt(a, 'cal-location');
    const gr = opt(a, 'grab-room');
    if (gr) {   // 폰이 카톡을 열어 그 방 대화·사진을 가져와 보내 줌 → wait로 받기
      const then = opt(a, 'then') || '정리해 주세요';
      await api('say', a.join(' '), link, { type: 'grab_room', room: gr, then });
      return console.log(`보냈어요 (폰이 카톡 「${gr}」 방을 가져와요 — wait로 받기)`);
    }
    const need = opt(a, 'need'), n = +(opt(a, 'n') || 1), st = noDot(opt(a, 'share-text')), sf = opt(a, 'share-files'), sto = opt(a, 'share-to');
    if (st != null || sf) {   // 카톡 공유창 띄우기: 주인이 받을 사람만 고르고 보내기
      const files = (sf || '').split(',').map(x => x.trim()).filter(Boolean);
      await api('say', a.join(' '), link, { type: 'share_kakao', text: st || '', files, to: sto || '' });
      return console.log(`보냈어요 (카톡 보내기 버튼: 글 ${st ? 'O' : 'X'}, 파일 ${files.length}개)`);
    }
    const act = ct && cs ? { type: 'calendar_add', title: ct, start: cs, end: ce || '', location: cl || '' }
      : need ? { type: 'upload_recent', kind: need, n: Math.min(Math.max(n, 1), 5) } : null;
    if (!a.join(' ').trim() && !act && !link) return console.log('보낼 글이 비어 있어요 (답할 게 없으면 say 하지 말고 그냥 wait)');
    await api('say', a.join(' '), link, act); console.log('보냈어요' + (act ? act.type === 'calendar_add' ? ' (폰이 캘린더에 넣어요)' : ' (폰이 최근 파일을 올려요 — wait로 받기)' : ''));
  },
  // 폰 직접 다루기: phone open|screen|tap|scroll|back|home|type|grab [--app 패키지] [--n 번호] [--text 글] [--dir up|down] [--then 할일] [--note 설명]
  // 폰이 한 동작을 하고 바뀐 화면을 「[폰 화면] …」 말로 보내 줌 → wait로 받아서 다음 동작을 정함
  async phone(a) {
    if (!a.length || /^\d+$/.test(a[0])) return C.apps(a);   // phone 7 = 예전 사용 시간 명령
    const op = a.shift(); const act = { type: 'phone', op };
    if (op === 'run') {   // phone run "open com.kakao.talk; tap 채팅; find 잘앤제니뜨; grab 령기오빠한테 보내 줘" — 폰이 혼자 쭉 진행
      const ckn = opt(a, 'check');   // phone run --check 버스 : 그 확인 단계를 하고 폰이 바로 답 (단계를 안 쓰면 미리 정한 단계)
      if (ckn) { const cfg = JSON.parse(fs.readFileSync(CFG, 'utf8')), c = (cfg.checks || {})[ckn] || CHECK[ckn]; if (c) { act.why = c.why; if (c.local) act.local = c.local; if (!a.filter(x => !/^--/.test(x)).length) a.push(c.plan); } }
      const shareText = noDot(opt(a, 'share-text')), shareFiles = opt(a, 'share-files');
      const ws = opt(a, 'wait'), waitSec = ws ? (+ws || 30) : 0;
      const send = a.includes('--send'), shot = a.includes('--shot'); const plan = a.filter(x => x !== '--shot' && x !== '--send').join(' ');
      if (send) act.send = true; if (shareText) act.shareText = shareText; if (shareFiles) act.shareFiles = shareFiles.split(',').map(x => x.trim()).filter(Boolean);
      act.steps = parsePlan(plan);
      if (shot) act.shot = true;
      const sentAt = Date.now();
      await api('say', '', '', act); const sayMs = Date.now() - sentAt;
      try { const cfg = JSON.parse(fs.readFileSync(CFG, 'utf8')); cfg.phoneAt = sentAt; fs.writeFileSync(CFG, JSON.stringify(cfg, null, 2), { mode: 0o600 }); } catch (_) {}   // wait가 몇 분 동안 빠르게 확인하게
      api1('status', ['폰 조작 중']).catch(() => {});   // 기다리지 않음
      if (waitSec) {   // --wait N : 폰이 보낸 결과 화면(「[폰 화면]」)까지 이 명령에서 바로 받음
        const until = sentAt + waitSec * 1000;
        while (Date.now() < until) {
          try {
            const cfg = JSON.parse(fs.readFileSync(CFG, 'utf8')), seen = Math.max(+cfg.seenAt || 0, sentAt - 1);
            const m = (await api1('inbox', [sentAt, 20], 35000)).filter(x => +x.at > seen && /^\[폰 화면\]/.test(x.t || ''));
            if (m.length) { cfg.seenAt = Math.max(...m.map(x => +x.at)); fs.writeFileSync(CFG, JSON.stringify(cfg, null, 2), { mode: 0o600 }); console.log(`폰 결과 (모두 ${((Date.now() - sentAt) / 1000).toFixed(1)}초, 그중 지시 보내기 ${(sayMs / 1000).toFixed(1)}초):\n` + m.map(line).join('\n')); process.exit(0); }
          } catch (_) { await new Promise(r => setTimeout(r, 800)); }
        }
        console.log(`${waitSec}초 안에 폰 결과가 안 왔어요 — wait로 받으세요`); process.exit(0);
      }
      console.log(`폰에 ${act.steps.length}단계를 시켰어요 — 끝나거나 막히면 「[폰 화면]」이 와요 (wait, 또는 다음부터 --wait 30)`);
      await new Promise(r => setTimeout(r, 300)); process.exit(0);
    }
    for (const k of ['app', 'text', 'dir', 'then', 'note']) { const v = opt(a, k); if (v != null) act[k] = v; }
    for (const k of ['n', 'x', 'y']) { const v = opt(a, k); if (v != null) act[k] = +v; }
    if (a.includes('--shot')) act.shot = true;
    await api('say', '', '', act); console.log(`폰에 시켰어요 (${op}) — wait로 바뀐 화면 받기`);
  },
  // nav [list | reset [출근|퇴근] | set 출근|퇴근 "단계; 단계"] : 알림 「길안내 시작」 버튼이 실행할 단계 (say --nav 출근 으로 붙임)
  async nav(a) {
    const cfg = JSON.parse(fs.readFileSync(CFG, 'utf8')); cfg.nav ||= {};
    // nav run 출근|퇴근 [back] : 길안내를 다시 시작 (실패 화면이면 back을 붙여 뒤로 가기부터)
    if (a[0] === 'run' && a[1]) {
      const plan = cfg.nav[a[1]] || NAV[a[1]]; if (!plan) return console.log('모르는 길안내: ' + a[1] + ' (nav list)');
      const pre = a.includes('back') ? 'back; wait 600; back; wait 600; ' : '';
      return C.phone(['run', pre + plan]);
    }
    if (a[0] === 'reset') { for (const k of a[1] ? [a[1]] : Object.keys(cfg.nav)) delete cfg.nav[k]; fs.writeFileSync(CFG, JSON.stringify(cfg, null, 2), { mode: 0o600 }); console.log('기본 단계로 되돌림'); }   // 저장해 둔 단계를 지우고 이 파일의 기본 단계로
    if (a[0] === 'set' && a[1] && a[2]) { cfg.nav[a[1]] = a.slice(2).join(' '); fs.writeFileSync(CFG, JSON.stringify(cfg, null, 2), { mode: 0o600 }); return console.log('저장: ' + a[1]); }
    for (const k of new Set([...Object.keys(NAV), ...Object.keys(cfg.nav)])) console.log(k + ': ' + (cfg.nav[k] || NAV[k]));
  },

  // weather [set <이름> <위도> <경도>] : 집·회사 오늘·내일 날씨 (met.no, 키 없음). 좌표는 이 컴퓨터에만 저장, 약 1km 단위로 뭉갬 (주소는 밖으로 안 보냄)
  async weather(a) {
    const cfg = JSON.parse(fs.readFileSync(CFG, 'utf8')); cfg.places ||= [];
    if (a[0] === 'set') {
      const [, name, lat, lon] = a; if (!name || isNaN(+lat) || isNaN(+lon)) return console.log('weather set 집 37.5 127.0');
      cfg.places = cfg.places.filter(p => p.name !== name).concat({ name, lat: Math.round(+lat * 100) / 100, lon: Math.round(+lon * 100) / 100 });
      fs.writeFileSync(CFG, JSON.stringify(cfg, null, 2)); return console.log('저장: ' + name);
    }
    if (!cfg.places.length) return console.log('장소가 없어요. overview의 집·회사 주소(동네)로 대략 좌표를 정해서 weather set 집 <위도> <경도> / weather set 회사 <위도> <경도>');
    const kst = t => new Date(new Date(t).getTime() + 9 * 3600e3).toISOString();
    const today = kst(Date.now()).slice(0, 10), tmr = kst(Date.now() + 86400e3).slice(0, 10);
    const KO = { clearsky: '맑음', fair: '대체로 맑음', partlycloudy: '구름 조금', cloudy: '흐림', fog: '안개', rain: '비', lightrain: '약한 비', heavyrain: '강한 비', rainshowers: '소나기', lightrainshowers: '약한 소나기', heavyrainshowers: '강한 소나기', sleet: '진눈깨비', lightsleet: '약한 진눈깨비', snow: '눈', lightsnow: '약한 눈', heavysnow: '많은 눈', snowshowers: '눈 소나기', rainandthunder: '뇌우' };
    const ko = c => { c = String(c || '').replace(/_(day|night|polartwilight)$/, ''); return KO[c] || KO[c.replace(/andthunder$/, '')] || c; };
    for (const p of cfg.places) {
      const r = await fetch(`https://api.met.no/weatherapi/locationforecast/2.0/compact?lat=${p.lat}&lon=${p.lon}`, { headers: { 'User-Agent': 'ourhome-ledger/1.0 github.com/aeongdoyeon/EtherEdit' }, signal: AbortSignal.timeout(20000) });
      if (!r.ok) { console.log(`${p.name}: 날씨를 못 받았어요 (HTTP ${r.status})`); continue; }
      const ts = (await r.json()).properties.timeseries;
      for (const day of [today, tmr]) {
        const hs = ts.filter(x => kst(x.time).startsWith(day) && x.data.next_1_hours);
        if (!hs.length) continue;
        const temps = hs.map(x => x.data.instant.details.air_temperature);
        const wet = hs.filter(x => /rain|sleet|snow|shower/.test(x.data.next_1_hours.summary.symbol_code) || x.data.next_1_hours.details.precipitation_amount > 0);
        const mm = wet.reduce((s, x) => s + x.data.next_1_hours.details.precipitation_amount, 0);
        const span = wet.length ? `${+kst(wet[0].time).slice(11, 13)}시~${+kst(wet.at(-1).time).slice(11, 13) + 1}시 ${ko(wet[0].data.next_1_hours.summary.symbol_code)} (합 ${mm.toFixed(1)}mm) → 우산 필요` : '비·눈 없음';
        console.log(`${p.name} ${day === today ? '오늘' : '내일'}(${day}): ${Math.round(Math.min(...temps))}~${Math.round(Math.max(...temps))}°C · ${span}`);
        console.log('  ' + hs.filter(x => +kst(x.time).slice(11, 13) % 3 === 0).map(x => `${+kst(x.time).slice(11, 13)}시 ${Math.round(x.data.instant.details.air_temperature)}° ${ko(x.data.next_1_hours.summary.symbol_code)}${x.data.next_1_hours.details.precipitation_amount ? ' ' + x.data.next_1_hours.details.precipitation_amount + 'mm' : ''}`).join(' | '));
      }
    }
  },
  // sub <서비스(일부)|키> [--status 사용중|해지예정|해지됨] [--amount 5940] [--period 월|년] [--next 2027-01-03] [--end 2027-01-03] [--note ..] : 구독 목록 고치기
  async sub(a) {
    const p = {}, m = { status: 'status', amount: 'amount', period: 'period', next: 'nextDate', end: 'endDate', note: 'note' };
    for (const [k, f] of Object.entries(m)) { const v = opt(a, k); if (v != null) p[f] = k === 'amount' ? +v : v; }
    if (!a.length || !Object.keys(p).length) return console.log('sub <서비스> --status 사용중 [--amount N --next YYYY-MM-DD --end .. --note ..]');
    const r = await api('sub', a.join(' '), p);
    console.log(`고침: ${r.service} · ${r.status} · ${r.amount}${r.next ? ' · 다음 ' + fmt(r.next).slice(0, 10) : ''}${r.end ? ' · 끝 ' + fmt(r.end).slice(0, 10) : ''}${r.note ? ' · ' + r.note : ''}`);
    if (r.next && new Date(r.next) < new Date() && r.status !== '해지됨') console.log('⚠ 다음 결제일이 지난 날짜예요 → --next 로 고쳐 주세요');
    if (p.status && p.note == null && r.note) console.log('⚠ 예전 메모가 남아 있어요: "' + r.note + '" → 맞지 않으면 --note 로 고치거나 --note "" 로 지우세요');
  },
  // holiday [YYYY-MM-DD] : 그날이 쉬는 날(주말, 공휴일, 대체공휴일)인지 (date.nager.at, 해마다 한 번 받아 둠)
  async holiday(a) {
    const d = a[0] || new Date(Date.now() + 9 * 3600e3).toISOString().slice(0, 10), y = d.slice(0, 4);
    const cfg = JSON.parse(fs.readFileSync(CFG, 'utf8')); cfg.holidays ||= {};
    if (!cfg.holidays[y]) {
      try { const r = await fetch(`https://date.nager.at/api/v3/PublicHolidays/${y}/KR`, { signal: AbortSignal.timeout(15000) }); cfg.holidays[y] = (await r.json()).map(h => [h.date, h.localName]); fs.writeFileSync(CFG, JSON.stringify(cfg, null, 2)); }
      catch (e) { console.log(`공휴일 목록을 못 받았어요 (${e.message}) — 주말만 확인: ` + ([0, 6].includes(new Date(d + 'T12:00:00+09:00').getUTCDay()) ? '쉬는 날 (주말)' : '평일')); return; }
    }
    const h = cfg.holidays[y].find(x => x[0] === d), wd = new Date(d + 'T12:00:00+09:00').getUTCDay();
    console.log(h ? `쉬는 날 (${h[1].replace(/·/g, '.')})` : wd === 0 || wd === 6 ? '쉬는 날 (주말)' : '평일');
  },
  // routine list | routine add <id> --when "평일 8:30 (공휴일 제외)" --title "출근길 안내" --what "할 일" | routine off|on <id> | routine del <id>
  // 루틴 목록은 주인 앱(모찌 메뉴)에 보여요. 실제로 그때 깨우는 건 이 세션의 예약 작업(create_trigger) — 만들 때 둘 다.
  async routine(a) {
    const sub = a.shift() || 'list';
    if (sub === 'list') { const rs = await api('routines'); return console.log(rs.map(r => `${r.id} | ${r.on ? '켜짐' : '꺼짐'} | ${r.when} | ${r.title} | ${r.what || ''}`).join('\n') || '루틴 없음'); }
    if (sub === 'del') return console.log('남은 루틴 ' + await api('routine_del', a[0]) + '개');
    if (sub === 'on' || sub === 'off') { const r = await api('routine', { id: a[0], on: sub === 'on' }); return console.log(`${r.id} ${r.on ? '켜짐' : '꺼짐'}`); }
    if (sub === 'add' || sub === 'set') {
      const o = { id: a.shift(), when: opt(a, 'when'), title: opt(a, 'title'), what: opt(a, 'what') };
      const r = await api('routine', o); return console.log(`저장: ${r.id} | ${r.when} | ${r.title}`);
    }
    console.log('routine list | add <id> --when .. --title .. --what .. | on|off <id> | del <id>');
  },
  // fixed list | fixed add --name 이름 --amount 16650 --day 21 [--account 하나은행] [--category 보험/금융] [--match DB손해] [--who 남편] | fixed del <이름>
  // 앱 「고정지출」의 직접 등록과 같은 목록. 같은 이름으로 add 하면 고쳐 씀. 이미 「추정」으로 잡힌 건 넣지 마세요 (카드로 나가는 건 카드값과 이중 계산)
  async fixed(a) {
    const sub = a.shift() || 'list';
    const show = l => console.log(l.map(f => `${f.name} | ${f.amount.toLocaleString()}원 | 매달 ${f.day}일 | ${f.account || '-'} | ${f.category} | 찾는 말 ${f.match || f.name}${f.who ? ' | ' + f.who : ''}`).join('\n') || '직접 등록한 고정지출 없음');
    if (sub === 'list') return show(await api('fixed'));
    if (sub === 'del') { const n = await api('fixed_del', a.join(' ')); return console.log('지웠어요, 남은 직접 등록 ' + n + '개'); }
    if (sub === 'add' || sub === 'set') {
      const o = { name: opt(a, 'name'), amount: Number(String(opt(a, 'amount') || '').replace(/[,원]/g, '')), day: Number(opt(a, 'day')) || 1,
        account: opt(a, 'account') || '', category: opt(a, 'category') || '주거/공과금', match: opt(a, 'match') || '', who: opt(a, 'who') || '' };
      if (!o.name || !(o.amount > 0)) return console.log('--name 과 --amount 가 필요해요');
      return show(await api('fixed_add', o));
    }
    console.log('fixed list | add --name .. --amount .. --day .. --account .. --category .. --match .. | del <이름>');
  },
  // recurstop [<이름> [YYYYMM]] : 저절로 찾은 반복 지출을 그 달까지만 보이게 (0이면 되돌리기). 그냥 쓰면 목록
  async recurstop(a) {
    if (!a.length) { const m = await api('recurstop'); return console.log(Object.entries(m).map(([k, v]) => `${k.replace(/^out:/, '')} | ${v}까지`).join('\n') || '그만둔 반복 항목이 없어요'); }
    const ym = /^\d+$/.test(a[a.length - 1]) ? +a.pop() : null;
    if (ym == null) return console.log('마지막 달을 YYYYMM으로 같이 써 주세요 (예: recurstop 넷플릭스 202612). 되돌리기는 0');
    const r = await api('recurstop', a.join(' '), ym); console.log(r.until ? `${r.key.replace(/^out:/, '')}: ${r.until}까지만 나가는 걸로 했어요` : `${r.key.replace(/^out:/, '')}: 다시 예정에 나와요`);
  },
  // raw <id> : 그 거래가 어떤 알림 글로 들어왔는지 원문 보기
  async raw(a) { if (!a[0]) return console.log('raw <id>'); console.log(await api('raw', a[0])); },
  // undup <지울 id> <남길 id> : 같은 결제가 두 번 저장된 것만 지움 (금액, 시각, 결제수단, 잔액, 가게가 똑같아야 함). 도연님이 지우라고 한 것만.
  // --force: 도연님이 지우라고 한 비슷한 중복 (결제수단, 시각이 달라도 됨). 금액이 같고 3일 안일 때만 지워지고, 지운 줄은 기록에 남음.
  async undup(a) { const f = a.includes('--force'); a = a.filter(x => x !== '--force'); if (a.length < 2) return console.log('undup <지울 id> <남길 id> [--force]'); await api('undup', a[0], a[1], f ? 'force' : ''); console.log('지웠어요: ' + a[0] + ' (남김 ' + a[1] + ')'); },
  async status(a) { await api('status', a.join(' ')); console.log(a.length ? '상태: ' + a.join(' ') : '상태 지움'); },   // status "카드값 찾아보는 중" — 채팅창에 모찌가 뭐 하는지 보임
  async inbox() { const m = await api('inbox'); console.log(m.map(line).join('\n') || '없음'); },
  async box(a) {       // box [검색어] : 보관함 (도연님·비서가 함께 쓰는 파일·링크·메모)
    const list = await api('box', a.join(' '));
    console.log(list.map(x => `${x.id} | ${fmt(x.at).slice(0, 10)} | ${x.kind} | ${x.title}${x.url ? ' | ' + x.url : ''}${x.file ? ` | 파일 ${x.file.name} → file ${x.file.id}` : ''}${x.memo ? ' | ' + x.memo.replace(/\n/g, ' / ').slice(0, 200) : ''}${x.tags ? ' | #' + x.tags : ''} | ${x.by}`).join('\n') || '비어 있음');
  },
  async keep(a) {      // keep --title 제목 [--url 링크] [--file 첨부id] [--memo 내용] [--tags 태그]
    const o = { title: opt(a, 'title') || '', url: opt(a, 'url') || '', fileId: opt(a, 'file') || '', memo: opt(a, 'memo') || '', tags: opt(a, 'tags') || '' };
    if (!o.memo && a.length) o.memo = a.join(' ');
    const r = await api('keep', o); console.log('보관함에 저장: ' + r.id + ' ' + r.title);
  },
  async unkeep(a) { console.log(await api('unkeep', a[0]) ? '지웠어요' : '없는 id'); },
  async history(a) {   // history <단어> : 지난 비서 대화 전체에서 찾기
    (await api('msgsearch', a.join(' '))).forEach(m => console.log(fmt(m.at) + ' | ' + (m.r === 'u' ? '도연님' : '비서') + ' | ' + m.t.replace(/\n/g, ' / ')));
  },
  async file(a) {      // file <id> : 도연님이 보낸 사진·파일을 받아 저장하고 경로 출력 (사진·PDF는 Read로 보면 됨)
    const f = await api('file', a[0]); if (!f) return console.log('없는 파일');
    const dir = path.join(os.tmpdir(), 'ledger-files'); fs.mkdirSync(dir, { recursive: true });
    const out = path.join(dir, a[0] + '-' + f.name.replace(/[\/\\:]/g, '_')); fs.writeFileSync(out, Buffer.from(f.data, 'base64'));
    console.log(out + '  (' + f.mime + ', ' + Math.round(fs.statSync(out).size / 1024) + 'KB)');
  },
  async wait(a) {      // wait [분=110] : 도연님이 앱 비서 탭에 말을 쓰면 출력하고 끝남 (10초마다 확인)
    const started = Date.now(), until = started + (+(a[0] || 110)) * 60000;
    const sid = (/cse_(\w+)/.exec(process.env.CLAUDE_CODE_REMOTE_SDK_URL || '') || [])[1];
    if (sid) api1('hello', ['https://claude.ai/code/session_' + sid]).catch(() => {});   // 앱의 「깨우기」 단추가 열 곳
    while (Date.now() < until) {
      try {
        // 이미 한 번 돌려준 말은 다시 안 줌 (답할 게 없는 「[폰 화면] 멈췄어요」 같은 것이 wait마다 되풀이되지 않게)
        const cfg = JSON.parse(fs.readFileSync(CFG, 'utf8')), seen = +cfg.seenAt || 0;
        const m = (await api('inbox')).filter(x => +x.at > seen);
        if (m.length) {
          cfg.seenAt = Math.max(...m.map(x => +x.at)); fs.writeFileSync(CFG, JSON.stringify(cfg, null, 2), { mode: 0o600 });
          console.log('새 말:\n' + m.map(line).join('\n')); api1('status', ['읽었다냥, 생각하는 중']).catch(() => {}); await new Promise(r => setTimeout(r, 300)); process.exit(0); }
      } catch (e) { console.error('확인 실패: ' + e.message); }
      // 방금 답한 직후 10분은 2초마다(대화가 이어질 때 빠르게), 그 뒤엔 10초마다
      // 폰 조작을 시킨 뒤 5분은 1.5초마다, 방금 답한 직후 10분은 2초마다, 그 뒤엔 10초마다
      let phoneAt = 0; try { phoneAt = +JSON.parse(fs.readFileSync(CFG, 'utf8')).phoneAt || 0; } catch (_) {}
      await new Promise(r => setTimeout(r, Date.now() - phoneAt < 5 * 60000 ? 1500 : Date.now() - started < 10 * 60000 ? 2000 : 10000));
    }
    console.log('시간 끝 (새 말 없음) — 다시 wait 하세요');
  },
  async update(a) {    // update <id> [--memo ..] [--category ..] [--learn]
    const id = a.shift(), p = {}, memo = opt(a, 'memo'), cat = opt(a, 'category');
    if (memo != null) p.memo = memo; if (cat) { p.category = cat; p.learn = a.includes('--learn'); }
    console.log(await api('update', id, p));
  },
  async add(a) {       // add --amount 20000 --merchant 시장 [--category 식비] [--type 지출] [--date "2026-12-05 13:00"] [--memo ..]
    const t = { amount: +opt(a, 'amount'), merchant: opt(a, 'merchant'), category: opt(a, 'category'), type: opt(a, 'type') || '지출', memo: opt(a, 'memo') || '', account: opt(a, 'account') }; const who = opt(a, 'who');
    const dt = opt(a, 'date'); if (dt) t.date = new Date(dt.replace(' ', 'T') + ':00+09:00').toISOString();
    t.who = who || (await load()).me; console.log(JSON.stringify(await api('add', t)));
  },
  async help() { console.log('명령: overview | search <단어..> [--limit N --days N] | recent [N] | month [YYYY-MM] | calendar | apps [일] | activity [N] | usage [일] | memory | remember <사실> | forget <단어> | msgs [N] | history <단어> | box [검색어] | keep --title .. [--url ..] [--file id] [--memo ..] [--tags ..] | unkeep <id> | weather [set 이름 위도 경도] | sub <서비스> [--status 사용중|해지예정|해지됨 --amount N --next 날짜 --end 날짜 --note ..] | holiday [날짜] | routine list|add|on|off|del | fixed list|add|del | raw <id> | undup <지울id> <남길id> [--force] | nav [list | run 출근|퇴근 [back] | set 출근|퇴근 "단계; …"] | status <지금 하는 일> | inbox | wait [분] | file <id> | say <메시지> [--nav 출근|퇴근 [--check 버스]] [--link URL] [--card "이름|링크|사진URL|가격" (여러 번)] [--cal-title .. --cal-start .. --cal-end .. --cal-location ..] [--need screenshot|download|photo --n N] [--share-text 글 --share-files id1,id2 --share-to 받는사람] [--grab-room 방이름 --then 할일] | phone run "단계; 단계…" [--shot] [--wait 초] | phone open|screen|tap|scroll|back|home|type|grab [--app 패키지 --n 번호 --text 글 --dir up|down --then 할일 --note 설명] | update <id> [--memo ..] [--category ..] [--learn] | add --amount N --merchant 이름 [--category ..] [--date ..] [--memo ..] [--who 이름] [--account 카드]'); }
};
const [cmd = 'help', ...rest] = [cmd0, ...args0];
process.env.TZ ||= 'Asia/Seoul';
(C[cmd] ? C[cmd](rest) : (console.log('없는 명령: ' + cmd), C.help())).catch(e => { console.error('오류: ' + e.message); process.exit(1); });
