/**
 * 우리집 자동 가계부 — Google Apps Script 서버 (v2)
 *
 * 들어오는 경로
 *  1) Gmail: 5분마다 카드/은행/쇼핑 메일을 읽어 자동 등록 (scanGmail)
 *  2) 핸드폰: 카드·은행 문자/알림을 전용 앱(Android)·단축어(iPhone)가 웹훅으로 전송 (doPost)
 *  3) 대시보드에서 수동 입력
 * 두 사람이 같은 대시보드 링크를 열면 10초 간격으로 변경 사항이 동기화됩니다.
 *
 * 거래 구분: 지출 / 수입 / 취소
 * 특수 카테고리(합계 계산에서 따로 다룸)
 *  - 내부이동 : 우리 통장끼리 옮긴 돈 → 지출·수입에서 제외
 *  - 카드대금 : 통장에서 카드값이 빠져나간 것 → 카드 결제가 이미 지출이므로 제외
 *  - 저축/투자: 적금·증권 등으로 보낸 돈 → 지출이 아니라 저축으로 집계
 *  - 월급 / 이자·환급 / 기타수입 : 수입 세부 분류
 */

var SHEET_TX = '거래';
var SHEET_RULES = '분류규칙';
var SHEET_BUDGET = '예산';
var SHEET_LOG = '수집로그';
var TX_HEADERS = ['ID', '일시', '구분', '금액', '가맹점', '카테고리', '누구', '결제수단', '출처', '메모', '원문', '소스ID', '등록시각', '잔액', '상대', '수정됨', '연결'];
var COL = {}; TX_HEADERS.forEach(function (h, i) { COL[h] = i; });
var LOG_HEADERS = ['일시', '보낸사람', '제목', '본문', '결과', '메시지ID'];
var SHEET_SUBS = '구독';
var SHEET_NOTICE = '예정';
var NOTICE_HEADERS = ['종류', '이름', '금액', '예정일', '받은시각'];
var SUB_HEADERS = ['키', '서비스', '상태', '금액', '통화', '주기', '다음결제일', '종료일', '메모', '이벤트일', '추정'];

var GMAIL_QUERY = '(승인 OR 결제 OR 입금 OR 출금 OR 영수증 OR 주문 OR 이용내역 OR 취소 OR 이체 OR 송금 OR 급여 OR 자동이체 OR 구독 OR 갱신 OR 플랜 OR 멤버십 OR 종료 OR subscription OR renew OR renewal OR receipt OR invoice) -in:spam -in:trash';
var DUP_WINDOW_MS = 10 * 60 * 1000;
var PAIR_WINDOW_MS = 60 * 60 * 1000;   // 통장 간 이동: 같은 금액 출금↔입금 1시간 이내
var EXCLUDED_CATS = { '내부이동': 1, '카드대금': 1 };
var CHAT_PKGS = ['com.kakao.talk', 'jp.naver.line.android', 'org.telegram.messenger'];
// 문자 앱: 은행·카드 문자만 받음 (본문에 금융 단어가 있어야)
var MSG_PKGS = ['com.samsung.android.messaging', 'com.google.android.apps.messaging', 'com.android.mms', 'com.lge.message', 'com.android.messaging'];
var FIN_TEXT = /은행|뱅크|카드|저축|애큐온|금고|신협|우체국|증권|페이|입금|출금|승인|잔액/;
// 카톡 알림톡 중 받아들일 채널 이름 (제목에 이 단어가 있어야 함)
// 폰 앱 알림은 금융 앱에서 온 것만 받음 (Slack·메일·업무 앱 알림 제외)
var FIN_APP = /카드|은행|뱅크|페이|pay|토스|toss|증권|저축|모니모|monimo|금고|신협|우체국|kbstar|kbcard|shinhan|hana|woori|nonghyup|nh\.|ibk|samsungcard|hyundaicard|lottecard|lcac|bccard|citibank|kakaobank|kbank|kakaopay|naverpay|payco|viva\.republica|monimo|한패스|머니/i;
var REPORT_WORDS = /리포트|report|매출|전일\s*대비|전주|대시보드|KPI|DAU|일간|주간|월간|순위|조회수/i;
var FIN_CHANNEL = /카드|은행|뱅크|페이|pay|Pay|PAY|모니모|monimo|증권|금고|신협|우체국|토스|보험|캐피탈|저축/;

/* ───────────── 설정 ───────────── */

function props_() { return PropertiesService.getScriptProperties(); }

function getConfig_() {
  var p = props_().getProperties();
  return {
    viewKey: p.VIEW_KEY, hookKey: p.WEBHOOK_KEY,
    me: p.ME_NAME || '나', partner: p.PARTNER_NAME || '남편',
    myEmail: p.MY_EMAIL || Session.getEffectiveUser().getEmail(),
    partnerEmail: p.PARTNER_EMAIL || '',
    ownNames: (p.OWN_NAMES || '').split(',').map(function (s) { return s.trim(); }).filter(Boolean),
    // 가계 지출에서 뺄 결제수단(법인카드 등). 설정 전에는 이름에 '법인'이 들어간 카드를 자동 제외
    excludedAccounts: p.EXCLUDED_ACCOUNTS != null ? p.EXCLUDED_ACCOUNTS.split('|').filter(Boolean) : null,
    meKey: p.ME_KEY, partnerKey: p.PARTNER_KEY,
    // 개인 결제수단: { "하나카드(체크)": "나" } → 주인의 개인 링크에서만 보임
    privateAccounts: JSON.parse(p.PRIVATE_ACCOUNTS || '{}'),
    // 저축 계좌: 이 계좌로 들어간 돈 = 저축. 정규식 (예: "애큐온|저축은행|57403")
    savingsRe: p.SAVINGS_ACCOUNTS ? new RegExp(p.SAVINGS_ACCOUNTS) : null,
    // 결제수단 별명: { "하나은행 ·07507": "월급통장" }
    aliases: JSON.parse(p.ACCOUNT_ALIASES || '{}'),
    cycleStart: Number(p.CYCLE_START || 25),              // 가계부 한 달 시작일 (월급일)
    savingsGoal: Number(p.SAVINGS_GOAL || 0),             // 한 달 저축 목표
    goalAccount: p.GOAL_ACCOUNT || '',                    // 목표를 채우는 저축 계좌 이름(별명)
    // 잔액 보여줄 통장: [{name, match(정규식), kind:'main'|'saving'|'private', owner}]
    accounts: linkPayco_(JSON.parse(p.ACCOUNTS || '[]')),
    balances: JSON.parse(p.BALANCES || '{}'),
    fixedManual: JSON.parse(p.FIXED_MANUAL || '[]'),
    recurStop: JSON.parse(p.RECUR_STOP || '{}'),        // 그만 나가는 반복 항목 { 'out:ChatGPT': 202612(마지막 달) }
    // 자동 규칙: [{who:'상대·가맹점에 포함될 글자', amount:금액(0=아무거나), type:'지출', category, name, memo}]
    smartRules: JSON.parse(p.SMART_RULES || '[]'),
    cards: JSON.parse(p.CARDS || '{}'),                 // 신용카드 결제일 { "삼성카드(3682)": {payDay: 13} }        // 직접 등록한 고정지출 [{name, amount, day, account, category, match}]             // 직접 맞춘 잔액 { 이름: {amount, at} }
    ssId: p.SPREADSHEET_ID
  };
}

/** 페이코 포인트 통장: 결제수단이 「PAYCO」, 「페이코카드」인 거래와 이어 줌 → 결제 알림의 「포인트 잔액」으로 저절로 맞음 */
function linkPayco_(list) {
  list.forEach(function (a) { if (a.kind === 'point' && /PAYCO|페이코/i.test(a.name + a.match)) a.match = 'PAYCO|페이코'; });
  return list;
}

/** 개인 링크 키가 없으면 만들기 */
function ensurePersonalKeys_() {
  var p = props_();
  if (!p.getProperty('ME_KEY')) p.setProperty('ME_KEY', randomKey_());
  if (!p.getProperty('PARTNER_KEY')) p.setProperty('PARTNER_KEY', randomKey_());
}

function ss_() {
  var id = props_().getProperty('SPREADSHEET_ID');
  return id ? SpreadsheetApp.openById(id) : SpreadsheetApp.getActiveSpreadsheet();
}

function randomKey_() {
  return Utilities.getUuid().replace(/-/g, '').slice(0, 20);
}

/**
 * ▶ 최초 1회 실행: 시트·키·자동 실행 트리거를 만듭니다.
 */
function setup() {
  var p = props_();
  var ss = null;
  if (p.getProperty('SPREADSHEET_ID')) { try { ss = SpreadsheetApp.openById(p.getProperty('SPREADSHEET_ID')); } catch (e) {} }
  if (!ss) { try { ss = SpreadsheetApp.getActiveSpreadsheet(); } catch (e) {} }
  if (!ss) {   // 독립 스크립트로 설치된 경우 자동 생성
    try { ss = SpreadsheetApp.create('우리집 가계부'); }
    catch (e) {
      throw new Error('스프레드시트를 만들 수 없어요. Google 저장공간(드라이브, Gmail, 포토 합계)이 꽉 찼는지 확인하세요: ' +
        'https://one.google.com/storage  (원래 오류: ' + e.message + ')');
    }
  }
  p.setProperty('SPREADSHEET_ID', ss.getId());
  if (!p.getProperty('VIEW_KEY')) p.setProperty('VIEW_KEY', randomKey_());
  if (!p.getProperty('WEBHOOK_KEY')) p.setProperty('WEBHOOK_KEY', randomKey_());
  if (!p.getProperty('LAST_GMAIL_SCAN')) p.setProperty('LAST_GMAIL_SCAN', String(Math.floor(Date.now() / 1000) - 3 * 86400));
  if (!p.getProperty('ME_NAME')) p.setProperty('ME_NAME', '나');
  if (!p.getProperty('PARTNER_NAME')) p.setProperty('PARTNER_NAME', '남편');

  ensureSheets_();
  var budget = ss.getSheetByName(SHEET_BUDGET);
  if (budget.getLastRow() < 2) {
    budget.getRange(2, 1, 6, 2).setValues([['전체', 2500000], ['식비', 600000], ['카페/간식', 100000],
      ['장보기', 400000], ['온라인쇼핑', 300000], ['교통', 150000]]);
  }

  ScriptApp.getProjectTriggers().forEach(function (t) { ScriptApp.deleteTrigger(t); });
  ScriptApp.newTrigger('scanGmail').timeBased().everyMinutes(5).create();
  ScriptApp.newTrigger('monthlyReport').timeBased().onMonthDay(1).atHour(9).create();

  scanGmail();
  var c = getConfig_();
  Logger.log('✅ 설정 완료\n대시보드 키: %s\n웹훅 키: %s', c.viewKey, c.hookKey);
}

var sheetsChecked_ = false;
/** 시트가 없으면 만들고, 새 버전에서 추가된 열 제목을 채웁니다 */
function ensureSheets_() {
  if (sheetsChecked_) return;
  var ss = ss_();
  ensureSheet_(ss, SHEET_TX, TX_HEADERS);
  ensureSheet_(ss, SHEET_RULES, ['키워드', '카테고리', '학습일']);
  ensureSheet_(ss, SHEET_BUDGET, ['카테고리', '월예산']);
  ensureSheet_(ss, SHEET_LOG, LOG_HEADERS);
  ensureSheet_(ss, SHEET_SUBS, SUB_HEADERS);
  ensureSheet_(ss, SHEET_NOTICE, NOTICE_HEADERS);
  sheetsChecked_ = true;
}

function ensureSheet_(ss, name, headers) {
  var sh = ss.getSheetByName(name) || ss.insertSheet(name);
  var cur = sh.getLastColumn() ? sh.getRange(1, 1, 1, sh.getLastColumn()).getValues()[0] : [];
  if (cur.length < headers.length || cur[0] !== headers[0]) {
    sh.getRange(1, 1, 1, headers.length).setValues([headers]).setFontWeight('bold');
    sh.setFrozenRows(1);
  }
  return sh;
}

/* ───────────── 진입점 ───────────── */

function doGet(e) {
  var prm = (e && e.parameter) || {};
  // 최초 설치: ?setup=설치토큰
  if (prm.setup && typeof SETUP_TOKEN !== 'undefined' && prm.setup === SETUP_TOKEN) {
    if (!props_().getProperty('VIEW_KEY') || !props_().getProperty('SPREADSHEET_ID')) setup();
    return setupPage_();
  }
  ensurePersonalKeys_();
  var c = getConfig_();
  if (prm.export === 'csv') {
    if (!viewerOf_(prm.k)) return json_({ ok: false, error: 'bad key' });
    return ContentService.createTextOutput(exportCsv_(prm.k)).setMimeType(ContentService.MimeType.CSV)
      .downloadAsFile('우리집가계부-' + Utilities.formatDate(new Date(), 'Asia/Seoul', 'yyyyMMdd') + '.csv');
  }
  // 안드로이드 앱: 화면(HTML)을 받아 폰에 저장해 두고 씀 → 화면을 고쳐도 앱 재설치 없이 다음 실행 때 자동 반영
  if (prm.app === 'ui') {
    if (!(c.hookKey && prm.h === c.hookKey) && !viewerOf_(prm.k)) return json_({ ok: false, error: 'bad key' });
    var tu = HtmlService.createTemplateFromFile('Index');
    tu.viewKey = c.viewKey;
    return json_({ ok: true, html: tu.evaluate().getContent() });
  }
  if (!viewerOf_(prm.k)) {
    return HtmlService.createHtmlOutput('<p style="font-family:sans-serif;padding:24px">링크가 올바르지 않습니다. 가계부 주소 전체(…?k=키)를 사용하세요.</p>');
  }
  // JSON API (점검·관리용): ?k=…&api=load|log|raw|rescan|relink
  // 점검용 JSON API는 공용 키 + 설치(관리자) 토큰이 모두 있어야 함 (메일 원문이 들어 있어서)
  if (prm.api && prm.k === c.viewKey && typeof SETUP_TOKEN !== 'undefined' && prm.t === SETUP_TOKEN) {
    try { return json_(jsonApi_(prm)); }
    catch (err) { return json_({ ok: false, error: String(err && err.message || err) }); }
  }
  var t = HtmlService.createTemplateFromFile('Index');
  t.viewKey = prm.k;
  return t.evaluate()
    .setTitle('우리집 가계부')
    .addMetaTag('viewport', 'width=device-width, initial-scale=1, viewport-fit=cover')
    .setXFrameOptionsMode(HtmlService.XFrameOptionsMode.ALLOWALL);
}

function jsonApi_(prm) {
  var k = prm.k;
  switch (prm.api) {
    case 'load': return apiLoad(k);
    case 'log': return { ok: true, log: readLog_(Number(prm.n) || 200, prm.result) };
    case 'raw': return { ok: true, raw: apiRaw(k, prm.id) };
    case 'rescan': return { ok: true, result: rescanGmail(Number(prm.days) || 30) };
    case 'delete': return { ok: apiDelete(k, prm.id) };
    case 'update': return { ok: apiUpdate(k, prm.id, JSON.parse(prm.patch)) };
    case 'brief': return { ok: true, sent: dailyBrief() };
    case 'subs': return { ok: true, subs: readSubs_() };
    case 'relink': return { ok: true, result: relinkAll_() };
    case 'dedupe': { var dd = dedupeAll_(); var rl = relinkAll_(); bump_(); return { ok: true, removed: dd, relinked: rl }; }
    case 'private': {
      var pm = JSON.parse(props_().getProperty('PRIVATE_ACCOUNTS') || '{}');
      var cc = getConfig_();
      var owner = prm.owner === 'partner' ? cc.partner : cc.me;
      if (pm[prm.account]) return { ok: false, error: '이미 개인 항목' };   // 공용 키로는 개인 지정만 가능(해제 불가)
      pm[prm.account] = owner;
      props_().setProperty('PRIVATE_ACCOUNTS', JSON.stringify(pm)); bump_();
      return { ok: true, accounts: Object.keys(pm).length };
    }
    case 'config': {
      var pc = props_();
      ['ACCOUNTS', 'CYCLE_START', 'SAVINGS_GOAL', 'GOAL_ACCOUNT'].forEach(function (k2) { if (prm[k2] != null) pc.setProperty(k2, prm[k2]); });
      bump_();
      return { ok: true, ACCOUNTS: pc.getProperty('ACCOUNTS') };
    }
    case 'balance': {
      var bb = JSON.parse(props_().getProperty('BALANCES') || '{}');
      bb[prm.name] = { amount: Number(prm.amount) || 0, at: prm.at || new Date().toISOString() };
      props_().setProperty('BALANCES', JSON.stringify(bb)); bump_();
      return { ok: true };
    }
    case 'add': return apiAdd(k, JSON.parse(prm.tx));
    case 'addrule': {
      var nr = JSON.parse(prm.rule), cur = JSON.parse(props_().getProperty('SMART_RULES') || '[]');
      cur = cur.filter(function (x) { return !(x.who === nr.who && Number(x.amount || 0) === Number(nr.amount || 0) && (x.type || '') === (nr.type || '')); });
      cur.push(nr); props_().setProperty('SMART_RULES', JSON.stringify(cur));
      var ap = applyRulesAll_(); bump_(); return { ok: true, rules: cur.length, applied: ap };
    }
    case 'delrule': {
      var dn = String(prm.name), cur2 = JSON.parse(props_().getProperty('SMART_RULES') || '[]');
      props_().setProperty('SMART_RULES', JSON.stringify(cur2.filter(function (x) { return x.name !== dn; })));
      var sh3 = ss_().getSheetByName(SHEET_TX), rs = sh3.getRange(2, 1, sh3.getLastRow() - 1, TX_HEADERS.length).getValues(), nn = 0;
      rs.forEach(function (r, i) {
        if (String(r[COL['가맹점']]) !== dn) return;
        var orig = cleanMerchant_(r[COL['상대']]) || cleanMerchant_(r[COL['가맹점']]);
        r[COL['가맹점']] = orig; r[COL['수정됨']] = '';
        r[COL['카테고리']] = autoCategory_({ type: r[COL['구분']], amount: Number(r[COL['금액']]), merchant: orig, counterparty: '', account: r[COL['결제수단']], raw: r[COL['원문']] }, getRules_(), getConfig_());
        sh3.getRange(i + 2, 1, 1, TX_HEADERS.length).setValues([r]); nn++;
      });
      bump_(); return { ok: true, reverted: nn };
    }
    case 'noticefix': {   // 거래로 잘못 들어간 결제 예정 안내, 카드사 출금완료 안내 줄 정리 (원문이 그런 안내인 줄만). dry=0일 때만 지움
      var shn = ss_().getSheetByName(SHEET_TX), rn = shn.getRange(2, 1, shn.getLastRow() - 1, TX_HEADERS.length).getValues(), hits = [];
      rn.forEach(function (r) {
        var raw = String(r[COL['원문']] || ''); if (!raw || r[COL['출처']] === '직접입력') return;
        var first = raw.split('\n\n[')[0];   // 합쳐진 원문은 첫 알림 기준
        if (parseNotice(first, new Date(r[COL['등록시각']] || r[COL['일시']])) || /결제\s*(대금|금액)[^\n]{0,30}(출금|결제)\s*(되었|됐|완료)/.test(first))
          hits.push({ id: r[COL['ID']], date: r[COL['일시']], amount: r[COL['금액']], merchant: r[COL['가맹점']], raw: first.slice(0, 120) });
      });
      if (prm.dry !== '0') return { ok: true, dry: true, hits: hits };
      hits.forEach(function (h) { apiDelete(k, String(h.id)); appendLog_([new Date(), '정리', '안내 줄 지움', h.raw, '지움 ' + h.id + ' ' + h.amount, '']); });
      flushLog_();
      return { ok: true, removed: hits.map(function (h) { return h.id; }) };
    }
    case 'renamefix': {   // 괄호가 빠졌던 가게 이름을 원문에서 다시 읽어 고침 (글자는 같고 괄호만 다른 경우만)
      var shf = ss_().getSheetByName(SHEET_TX), rf = shf.getRange(2, 1, shf.getLastRow() - 1, TX_HEADERS.length).getValues(), nf = 0;
      var bare = function (x) { return String(x).replace(/[\s()]/g, ''); };
      rf.forEach(function (r, i) {
        if (r[COL['수정됨']] === 'Y' || !r[COL['원문']]) return;
        var raw = String(r[COL['원문']]).split(/\n\n/)[0].replace(/^\[[^\]]*\]\s*/, '');
        var t = parseMessage(raw, { now: new Date(r[COL['일시']]) });
        if (!t || t.merchant === r[COL['가맹점']] || bare(t.merchant) !== bare(r[COL['가맹점']])) return;
        shf.getRange(i + 2, COL['가맹점'] + 1).setValue(t.merchant); nf++;
      });
      bump_(); return { ok: true, fixed: nf };
    }
    case 'assist': props_().setProperty('ASSIST', JSON.stringify(JSON.parse(prm.cfg))); bump_(); return { ok: true };
    case 'activity': return { ok: true, activity: readActivity_(Number(prm.n) || 100) };
    case 'activityapps': props_().setProperty('ACTIVITY_APPS', JSON.stringify(JSON.parse(prm.list))); return { ok: true };
    case 'phone': return { ok: true, phone: phoneSummary_(Number(prm.days) || 14) };
    case 'triggers': {   // 시간 트리거 목록, ensure=monthlyReport 면 없을 때 만듦
      var tr = ScriptApp.getProjectTriggers().map(function (t) { return t.getHandlerFunction(); });
      if (prm.ensure === 'monthlyReport' && tr.indexOf('monthlyReport') < 0) { ScriptApp.newTrigger('monthlyReport').timeBased().onMonthDay(1).atHour(9).create(); tr.push('monthlyReport(새로)'); }
      return { ok: true, triggers: tr };
    }
    case 'phonepause': {   // 폰 사용기록 수집 멈춤/다시(on=1|0), since(yyyy-MM-dd)가 있으면 그날 0시부터 그 사람 기록 지움
      if (prm.on === '1') props_().setProperty('PHONE_PAUSE', '1'); else if (prm.on === '0') props_().deleteProperty('PHONE_PAUSE');
      return { ok: true, paused: !!props_().getProperty('PHONE_PAUSE'), wiped: prm.since ? wipePhone_(prm.since, getConfig_().me) : null };
    }
    case 'usage': return { ok: true, usage: usageSummary_(Number(prm.days) || 30) };
    case 'replay': return { ok: true, merged: replayMerge_(new Date(prm.since)) };
    case 'rules': props_().setProperty('SMART_RULES', JSON.stringify(JSON.parse(prm.list))); bump_(); return { ok: true };
    case 'noticeblank': {   // 이름도 제대로 된 날짜도 없는 빈 안내 줄만 치움. dry=0일 때만
      var shb = ss_().getSheetByName(SHEET_NOTICE), nb = shb.getLastRow(), rb = nb > 1 ? shb.getRange(2, 1, nb - 1, NOTICE_HEADERS.length).getValues() : [], gone = [];
      for (var bi = rb.length - 1; bi >= 0; bi--) if (!String(rb[bi][1]).trim() && !(new Date(rb[bi][3] || NaN).getFullYear() > 2000)) { gone.push(rb[bi].map(String)); if (prm.dry === '0') shb.deleteRow(bi + 2); }
      if (prm.dry === '0') bump_(); return { ok: true, dry: prm.dry !== '0', total: rb.length, last: rb.length ? rb[rb.length - 1].map(String) : null, rows: gone };
    }
    case 'notice':
      if (!prm.name || !(Number(prm.amount) > 0) || isNaN(new Date(prm.due || NaN).getTime())) return { ok: false, error: 'name, amount, due 필요' };
      upsertNotice_({ kind: prm.kind || '카드대금', name: prm.name, amount: Number(prm.amount), dueDate: new Date(prm.due) }, new Date()); bump_(); return { ok: true };
    case 'card': return { ok: apiSetCard(k, prm.name, prm.payDay, prm.from) };
    case 'fixed': return { ok: apiSetFixed(k, JSON.parse(prm.list)) };
    case 'recurstop': return { ok: apiSetRecurStop(k, prm.key, prm.ym) };
    case 'budget': return { ok: apiSetBudget(k, prm.name, Number(prm.amount) || 0) };
    case 'accounts': {
      var pp = props_();
      if (prm.savings) pp.setProperty('SAVINGS_ACCOUNTS', prm.savings);
      if (prm.aliases) pp.setProperty('ACCOUNT_ALIASES', JSON.stringify(Object.assign(JSON.parse(pp.getProperty('ACCOUNT_ALIASES') || '{}'), JSON.parse(prm.aliases))));
      bump_();
      return { ok: true };
    }
    case 'settings': return { ok: apiSetSettings(k, { ownNames: prm.ownNames, me: prm.me, partner: prm.partner }) };
    default: return { ok: false, error: 'unknown api' };
  }
}

function setupPage_() {
  ensurePersonalKeys_();
  var c = getConfig_();
  var url = ScriptApp.getService().getUrl();
  var dash = url + '?k=' + c.viewKey;
  var ssUrl = SpreadsheetApp.openById(c.ssId).getUrl();
  var row = function (label, val, note) {
    return '<div class="r"><div class="l">' + label + '</div><div class="v" onclick="cp(this)">' + val + '</div>' + (note ? '<div class="n">' + note + '</div>' : '') + '</div>';
  };
  var html = '<style>body{font-family:-apple-system,"Apple SD Gothic Neo","Noto Sans KR",sans-serif;background:#f5f4f0;color:#191919;margin:0;padding:20px 16px}' +
    'h1{font-size:22px}.r{background:#fff;border-radius:14px;padding:14px;margin:10px 0}.l{font-size:13px;color:#666}' +
    '.v{font-size:14px;word-break:break-all;margin-top:6px;padding:10px;background:#f0efea;border-radius:10px;cursor:pointer}.n{font-size:12px;color:#888;margin-top:6px}' +
    'a.b{display:block;text-align:center;background:#191919;color:#fff;padding:14px;border-radius:12px;text-decoration:none;font-weight:700;margin-top:14px}</style>' +
    '<h1>✅ 가계부 설치 완료</h1><p>칸을 누르면 복사돼요.</p>' +
    row('📱 앱에 넣을 「웹 앱 주소」', url) +
    row('🔑 앱에 넣을 「웹훅 키」', c.hookKey) +
    row('📊 공용 가계부 주소 (개인 항목 없이 공용만)', dash, '이 주소는 두 사람만 알고 있어야 해요.') +
    row('🔒 ' + c.me + ' 개인 링크 (공용 + ' + c.me + '의 개인 카드, 계좌)', url + '?k=' + c.meKey, c.me + '만 쓰세요.') +
    row('🔒 ' + c.partner + ' 개인 링크 (공용 + ' + c.partner + '의 개인 카드, 계좌)', url + '?k=' + c.partnerKey, c.partner + '에게만 보내세요.') +
    '<a class="b" href="' + dash + '" target="_top">가계부 열기</a>' +
    '<p style="font-size:12px;color:#888;margin-top:20px">원본 데이터: <a href="' + ssUrl + '" target="_top">우리집 가계부 스프레드시트</a></p>' +
    '<script>function cp(el){var ok=function(){el.style.background="#d8ecd9";setTimeout(function(){el.style.background=""},700)};' +
    'var sel=function(){var r=document.createRange();r.selectNodeContents(el);var s=getSelection();s.removeAllRanges();s.addRange(r);try{document.execCommand("copy");ok()}catch(e){}};' +
    'if(navigator.clipboard){navigator.clipboard.writeText(el.textContent).then(ok,sel)}else sel()}</script>';
  return HtmlService.createHtmlOutput(html).setTitle('가계부 설치 완료')
    .addMetaTag('viewport', 'width=device-width, initial-scale=1');
}

/**
 * 웹훅: POST {key, text, who, source}
 */
function doPost(e) {
  var body = {};
  try { body = JSON.parse(e.postData.contents); } catch (err) { body = e.parameter || {}; }
  if (body.rpc) return json_(appRpc_(body));
  if (body.at) return json_(assistCmd_(body));
  if (body.pair) return json_(assistPair_(body));
  var key = body.key || (e.parameter && e.parameter.key), cfgK = getConfig_();
  // 아이폰(단축어 자동화): 각자 개인 링크 키로 문자, 메일 글만 보낼 수 있음 → 누구 거래인지는 키로 정함
  if (key && (key === cfgK.partnerKey || key === cfgK.meKey) && !body.phoneUsage && !body.appEvents) {
    body.who = key === cfgK.partnerKey ? cfgK.partner : cfgK.me; body.source = body.source || '아이폰'; body.pkg = ''; key = cfgK.hookKey;
  }
  if (body.apkUp) return json_(apkUpload_(body.apkUp));   // 새 앱 올리기 (도연님 허용 2026-12-08, 비공개 토큰은 저장소에 없음)
  if (key !== cfgK.hookKey) return json_({ ok: false, error: 'bad key' });
  if (body.phoneUsage) return json_(savePhoneUsage_(body));
  if (body.appEvents) return json_(saveAppEvents_(body));

  ensureSheets_();
  var texts = body.texts || [body.text];
  var results = texts.filter(Boolean).map(function (text) {
    var res, nt, other = false;   // other: 돈과 상관없는 알림, 대화 → 내용은 기록에 남기지 않음
    // 카톡 등 메신저: 제목(채널명)이 금융 채널일 때만 (친구 대화의 "5만원 이체해줘" 같은 것 제외)
    var title = String(text).split('\n')[0];
    var pkg = String(body.pkg || ''), isChat = CHAT_PKGS.indexOf(pkg) >= 0;
    if (isChat && !FIN_CHANNEL.test(title)) {
      other = true; res = { ok: false, reason: '일반 대화(금융 채널 아님)' };
    } else if (MSG_PKGS.indexOf(pkg) >= 0 && !FIN_TEXT.test(text)) {
      other = true; res = { ok: false, reason: '금융 문자가 아님' };
    } else if (body.source === '알림' && pkg && !isChat && MSG_PKGS.indexOf(pkg) < 0 && !FIN_APP.test(pkg + ' ' + (body.app || ''))) {
      other = true; res = { ok: false, reason: '금융 앱 알림이 아님(' + (body.app || pkg) + ')' };
    } else if ((nt = parseNotice(text, new Date()))) {
      upsertNotice_(nt, new Date()); bump_();
      res = { ok: false, reason: '결제 예정 안내(' + nt.kind + ' ' + nt.amount + ')' };
    } else if (REPORT_WORDS.test(text) || /결제\s*금액[\s\S]{0,40}출금[\s\S]{0,20}기준/.test(text)) {
      res = { ok: false, reason: '거래가 아닌 리포트, 안내' };
    } else {
      var parsed = parseMessage(text, { fx: getFx_() });
      if (parsed && !parsed.account && body.app) parsed.account = String(body.app);
      if (parsed && body.app) parsed.via = String(body.app);
      res = !parsed ? { ok: false, reason: '거래 문자가 아님' } : addTransaction_(parsed, {
        who: body.who, source: body.source || '핸드폰',
        sourceId: 'm:' + Utilities.base64EncodeWebSafe(Utilities.computeDigest(Utilities.DigestAlgorithm.MD5, String(text) + (body.who || '')))
      });
    }
    appendLog_([new Date(), '앱:' + (body.app || body.pkg || '') + ' / ' + (body.who || ''), '(' + (body.source || '알림') + ') ' + (other ? '' : title.slice(0, 80)),
      other ? '' : String(text).slice(0, 1500), res.ok ? '등록 ' + res.type + ' ' + res.amount + ' ' + res.merchant : (res.reason || '실패'), '']);
    return res;
  });
  flushLog_();
  return json_({ ok: true, results: results });
}

/** 안드로이드 앱 → 서버 함수 호출 (웹에서 google.script.run 으로 부르는 것과 같은 함수만) */
function appRpc_(b) {
  var c = getConfig_();
  // 안드로이드 앱(웹훅 키) 또는 아이폰 홈 화면 앱(가계부 링크 키)
  if (!(c.hookKey && b.h === c.hookKey) && !viewerOf_(b.k)) return { ok: false, error: 'bad key' };
  var fns = { apiLoad: apiLoad, apiVersion: apiVersion, apiRaw: apiRaw, apiUpdate: apiUpdate, apiAdd: apiAdd, apiDelete: apiDelete,
    apiSetBudget: apiSetBudget, apiSetSettings: apiSetSettings, apiSetCard: apiSetCard, apiSetFixed: apiSetFixed, apiSetBalance: apiSetBalance,
    apiSetPrivate: apiSetPrivate, apiScanNow: apiScanNow, apiUnlock: apiUnlock, apiSetRecurStop: apiSetRecurStop,
    apiPhotoSet: apiPhotoSet, apiPhotoGet: apiPhotoGet, apiUsage: apiUsage, apiAssist: apiAssist, apiAppVer: apiAppVer, apiAppPart: apiAppPart };
  var f = fns[b.rpc];
  if (!f) return { ok: false, error: 'unknown function' };
  try { return { ok: true, result: f.apply(null, [b.k].concat(b.args || [])) }; }
  catch (err) { return { ok: false, error: String(err && err.message || err) }; }
}

function json_(o) {
  return ContentService.createTextOutput(JSON.stringify(o)).setMimeType(ContentService.MimeType.JSON);
}

/* ───────────── 환율 (해외 결제 원화 환산) ───────────── */

function getFx_() {
  var cache = CacheService.getScriptCache();
  var hit = cache.get('FX');
  if (hit) return JSON.parse(hit);
  var fx = {};
  try {
    var ss = ss_();
    var sh = ss.getSheetByName('환율');
    if (!sh) {
      sh = ss.insertSheet('환율');
      var curs = ['USD', 'EUR', 'JPY', 'CNY', 'GBP'];
      sh.getRange(1, 1, curs.length, 2).setValues(curs.map(function (c) { return [c, '=GOOGLEFINANCE("CURRENCY:' + c + 'KRW")']; }));
      SpreadsheetApp.flush();
    }
    sh.getRange(1, 1, 5, 2).getValues().forEach(function (r) { if (r[0] && Number(r[1]) > 0) fx[r[0]] = Math.round(Number(r[1]) * 100) / 100; });
  } catch (e) {}
  cache.put('FX', JSON.stringify(fx), 6 * 3600);
  return fx;
}

/* ───────────── Gmail 자동 수집 ───────────── */

function emailText_(msg) {
  var body = msg.getPlainBody() || '';
  if (body.replace(/\s/g, '').length < 20) {   // HTML 전용 메일
    body = String(msg.getBody() || '').replace(/<style[\s\S]*?<\/style>/gi, ' ').replace(/<br\s*\/?>|<\/(p|div|tr|li|h\d)>/gi, '\n')
      .replace(/<\/t[dh]>/gi, ' ').replace(/<[^>]+>/g, ' ').replace(/&nbsp;/g, ' ').replace(/&amp;/g, '&').replace(/&lt;/g, '<').replace(/&gt;/g, '>');
  }
  return body.replace(/[ \t ]+/g, ' ').replace(/\n\s*\n+/g, '\n').trim();
}

function whoForMsg_(msg, c) {
  var from = msg.getFrom();
  var to = (msg.getTo() + ',' + msg.getCc()).toLowerCase();
  var isPartner = /\+(partner|husband|nampyeon)@/.test(to) ||
    (c.partnerEmail && from.toLowerCase().indexOf(c.partnerEmail.toLowerCase()) >= 0);
  return isPartner ? c.partner : c.me;
}

function processMessage_(msg, c, existing) {
  var from = msg.getFrom();
  var fromName = from.replace(/<.*>/, '').replace(/"/g, '').trim();
  var subject = msg.getSubject();
  var body = emailText_(msg);
  var parsed = parseEmail(subject, body, fromName, { fx: getFx_(), now: msg.getDate() });   // 본문에 날짜가 없으면 메일 받은 시각
  var raw = (subject + '\n' + body).slice(0, 1800);
  var result;
  var sub = null;
  try { sub = parseSubscription(subject, body, fromName, msg.getDate()); } catch (e) {}
  if (sub && whoForMsg_(msg, c) === c.me) upsertSub_(sub, msg.getDate());
  if (!parsed) {
    result = '파싱안됨';
    var fw = unwrapForwardedSms(subject, body);
    var nt = parseNotice(fw ? fw.text : subject + ' ' + body, msg.getDate());
    if (nt) { upsertNotice_(nt, msg.getDate()); result = '예정 ' + nt.kind + ' ' + nt.amount; }
    var stale = existing && existing['g:' + msg.getId()];
    if (stale && stale.data[COL['수정됨']] !== 'Y') { staleRows_.push(stale.row); result = '파싱안됨(삭제)'; }
  } else {
    parsed.raw = raw;
    var sid = 'g:' + msg.getId();
    if (existing && existing[sid]) {
      updateParsed_(existing[sid], parsed);
      result = '재분석';
    } else {
      var r = addTransaction_(parsed, { who: whoForMsg_(msg, c), source: '메일', sourceId: sid });
      result = r.ok ? '등록 ' + parsed.type + ' ' + parsed.amount + ' ' + parsed.merchant : (r.reason || '실패');
    }
  }
  if (sub) result += ', 구독 ' + sub.service + ' ' + (sub.status === 'canceling' ? '해지예정' : '활성');
  appendLog_([msg.getDate(), from, subject, body.slice(0, 1500), result, msg.getId()]);
  return result;
}

var staleRows_ = [];

function scanGmail() {
  ensureSheets_();
  try { ensureTriggers_(); } catch (e) {}
  var p = props_();
  var c = getConfig_();
  var last = Number(p.getProperty('LAST_GMAIL_SCAN') || 0);
  var started = Math.floor(Date.now() / 1000);
  var threads = GmailApp.search(GMAIL_QUERY + ' after:' + last, 0, 100);
  var added = 0;
  threads.forEach(function (th) {
    th.getMessages().forEach(function (msg) {
      if (msg.getDate().getTime() / 1000 < last) return;
      if (/^등록/.test(processMessage_(msg, c, null))) added++;
    });
  });
  p.setProperty('LAST_GMAIL_SCAN', String(started - 60));
  flushLog_();
  return added;
}

/** 최근 N일 메일을 다시 읽어 기존 거래는 새 규칙으로 재분석, 빠진 거래는 추가 */
function rescanGmail(days) {
  ensureSheets_();
  var c = getConfig_();
  var sh = ss_().getSheetByName(SHEET_TX);
  var existing = {};
  if (sh.getLastRow() > 1) {
    sh.getRange(2, 1, sh.getLastRow() - 1, TX_HEADERS.length).getValues().forEach(function (r, i) {
      if (String(r[COL['소스ID']]).indexOf('g:') === 0) existing[r[COL['소스ID']]] = { row: i + 2, data: r };
    });
  }
  var after = Math.floor(Date.now() / 1000) - Math.min(days, 120) * 86400;
  var threads = GmailApp.search(GMAIL_QUERY + ' after:' + after, 0, 300);
  var counts = {};
  var deadline = Date.now() + 4.5 * 60 * 1000;
  for (var i = 0; i < threads.length && Date.now() < deadline; i++) {
    threads[i].getMessages().forEach(function (msg) {
      if (msg.getDate().getTime() / 1000 < after) return;
      var r = processMessage_(msg, c, existing).split(' ')[0];
      counts[r] = (counts[r] || 0) + 1;
    });
  }
  flushLog_();
  // 새 규칙에서 거래가 아닌 것으로 판단된 옛 기록(예: 결제 예정 알림) 삭제
  var sh2 = ss_().getSheetByName(SHEET_TX);
  staleRows_.sort(function (a, b) { return b - a; }).forEach(function (r) { sh2.deleteRow(r); });
  counts.removed = staleRows_.length; staleRows_ = [];
  counts.dedup = dedupeAll_();
  counts.relink = relinkAll_();
  bump_();
  return counts;
}

function updateParsed_(ex, t) {
  var sh = ss_().getSheetByName(SHEET_TX);
  var r = ex.data;
  var edited = r[COL['수정됨']] === 'Y';     // 직접 고친 거래는 이름·금액·구분·분류를 덮어쓰지 않음
  r[COL['일시']] = t.date;
  if (!edited) { r[COL['구분']] = t.type; r[COL['금액']] = t.amount; r[COL['가맹점']] = t.merchant; }
  if (t.memo && !r[COL['메모']]) r[COL['메모']] = t.memo;
  r[COL['결제수단']] = t.account || r[COL['결제수단']];
  r[COL['원문']] = String(t.raw || '').slice(0, 1800);
  r[COL['잔액']] = t.balance || '';
  r[COL['상대']] = t.counterparty || '';
  if (r[COL['수정됨']] !== 'Y') {
    if (applySmartRules_(t, getConfig_())) { r[COL['가맹점']] = t.merchant; r[COL['카테고리']] = t.category; r[COL['수정됨']] = 'Y'; if (t.memo) r[COL['메모']] = t.memo; }
    else r[COL['카테고리']] = autoCategory_(t, getRules_(), getConfig_());
    r[COL['연결']] = '';
  }
  sh.getRange(ex.row, 1, 1, TX_HEADERS.length).setValues([r]);
}

/* ───────────── 예정 알림 ───────────── */

function upsertNotice_(n, at) {
  var sh = ss_().getSheetByName(SHEET_NOTICE);
  var rows = sh.getLastRow() > 1 ? sh.getRange(2, 1, sh.getLastRow() - 1, NOTICE_HEADERS.length).getValues() : [];
  for (var i = 0; i < rows.length; i++) {
    if (rows[i][0] === n.kind && rows[i][1] === n.name && new Date(rows[i][3]).toDateString() === n.dueDate.toDateString()) {
      sh.getRange(i + 2, 1, 1, NOTICE_HEADERS.length).setValues([[n.kind, n.name, n.amount, n.dueDate, at]]); return;
    }
  }
  sh.appendRow([n.kind, n.name, n.amount, n.dueDate, at]);
}

function readNotices_() {
  var sh = ss_().getSheetByName(SHEET_NOTICE);
  if (!sh || sh.getLastRow() < 2) return [];
  var since = Date.now() - 70 * 86400000;
  return sh.getRange(2, 1, sh.getLastRow() - 1, NOTICE_HEADERS.length).getValues()
    .filter(function (r) { return r[0] && new Date(r[3]).getTime() > since; })
    .map(function (r) { return { kind: r[0], name: r[1], amount: Number(r[2]) || 0, dueDate: new Date(r[3]).toISOString() }; });
}

/* ───────────── 구독 비서 ───────────── */

function upsertSub_(sub, eventDate) {
  var sh = ss_().getSheetByName(SHEET_SUBS);
  var n = sh.getLastRow();
  var rows = n > 1 ? sh.getRange(2, 1, n - 1, SUB_HEADERS.length).getValues() : [];
  var idx = -1;
  for (var i = 0; i < rows.length; i++) if (rows[i][0] === sub.key) { idx = i; break; }
  var cur = idx >= 0 ? rows[idx] : [sub.key, '', '', '', '', '', '', '', '', new Date(0), ''];
  var newer = new Date(eventDate).getTime() >= new Date(cur[9] || 0).getTime();
  var set = function (col, v) { if (v === undefined || v === null || v === '' || v === 0) return; if (newer || cur[col] === '' || cur[col] == null) cur[col] = v; };
  set(1, sub.service);
  if (newer) cur[2] = sub.status === 'canceling' ? '해지예정' : '활성';
  set(3, sub.amount); set(4, sub.currency); set(5, sub.period);
  if (sub.nextDate) set(6, sub.nextDate);
  if (sub.endDate) set(7, sub.endDate);
  if (newer && sub.status === 'active' && !sub.endDate) cur[7] = '';      // 다시 구독함
  set(8, sub.note);
  if (newer) { cur[9] = eventDate; cur[10] = sub.estimated ? 'Y' : ''; }
  if (idx >= 0) sh.getRange(idx + 2, 1, 1, SUB_HEADERS.length).setValues([cur]);
  else sh.appendRow(cur);
}

/** 비서가 구독을 직접 고침: 서비스 이름(일부)이나 키로 찾아 상태·금액·날짜·메모 바꾸기. 이벤트일을 지금으로 → 옛 메일이 덮어쓰지 않음 */
function editSub_(q, p) {
  var sh = ss_().getSheetByName(SHEET_SUBS), n = sh.getLastRow();
  var rows = n > 1 ? sh.getRange(2, 1, n - 1, SUB_HEADERS.length).getValues() : [];
  var q0 = q; q = String(q || '').toLowerCase().replace(/\s/g, '');
  var hit = rows.map(function (r, i) { return i; }).filter(function (i) { return rows[i][0] && (String(rows[i][0]).toLowerCase() === q || String(rows[i][1]).toLowerCase().replace(/\s/g, '').indexOf(q) >= 0); });
  if (!hit.length) {   // 목록에 없던 구독(카드 결제로만 보이던 것)도 상태를 정하면 새 줄로 넣음
    var nk = (/[a-z0-9]+|[가-힣]+/.exec(q) || [''])[0];
    if (p.status == null || nk.length < 2) throw new Error('그런 구독이 없어요: ' + q);
    rows.push([nk, String(q0).trim().slice(0, 60), '활성', '', '', '월', '', '', '', '', '']); hit = [rows.length - 1];
  }
  if (hit.length > 1) throw new Error('여러 개예요: ' + hit.map(function (i) { return rows[i][1] + '(' + rows[i][0] + ')'; }).join(', ') + ' — 키로 다시');
  var cur = rows[hit[0]], st = { '사용중': '활성', '사용 중': '활성', '활성': '활성', 'active': '활성', '해지예정': '해지예정', 'canceling': '해지예정', '해지': '해지됨', '해지됨': '해지됨', 'canceled': '해지됨' };
  if (p.status != null) { if (!st[p.status]) throw new Error('상태는 사용중, 해지예정, 해지됨'); cur[2] = st[p.status]; if (cur[2] === '활성' && p.endDate == null) cur[7] = ''; }
  if (p.amount != null && !isNaN(+p.amount)) cur[3] = +p.amount;
  if (p.period) cur[5] = String(p.period);
  var dt = function (v) { return v ? new Date(String(v).length <= 10 ? v + 'T00:00:00+09:00' : v) : ''; };
  if (p.nextDate != null) cur[6] = dt(p.nextDate);
  if (p.endDate != null) cur[7] = dt(p.endDate);
  if (p.note != null) cur[8] = String(p.note).slice(0, 300);
  cur[9] = new Date(); cur[10] = '';
  sh.getRange(hit[0] + 2, 1, 1, SUB_HEADERS.length).setValues([cur]); bump_();
  return { key: cur[0], service: cur[1], status: cur[2], amount: cur[3], next: cur[6], end: cur[7], note: cur[8] };
}

function readSubs_() {
  var sh = ss_().getSheetByName(SHEET_SUBS);
  if (!sh || sh.getLastRow() < 2) return [];
  return sh.getRange(2, 1, sh.getLastRow() - 1, SUB_HEADERS.length).getValues().filter(function (r) { return r[0]; }).map(function (r) {
    var d = function (v) { return v instanceof Date ? v.toISOString() : (v ? new Date(v).toISOString() : null); };
    return { key: r[0], service: r[1], status: r[2], amount: Number(r[3]) || 0, currency: r[4] || '', period: r[5] || '월',
      nextDate: d(r[6]), endDate: d(r[7]), note: r[8] || '', eventDate: d(r[9]), estimated: r[10] === 'Y' };
  });
}

/** 해지한 구독 { 키: 해지한 때 } → 「앞으로 나갈 돈」에서 뺌. 본인이 아닌 화면에는 그 화면에 보이는 거래와 이어지는 것만 */
function subsOff_(viewer, txs) {
  var m = {};
  readSubs_().forEach(function (s) {
    if (s.status !== '해지됨' && s.status !== '해지예정') return;
    var k = String(s.key).toLowerCase();
    if (viewer.role === 'me' || txs.some(function (t) { return String(t.merchant).toLowerCase().indexOf(k) >= 0; })) m[k] = s.eventDate || new Date(0).toISOString();
  });
  return m;
}

/** 매일 아침: 2일 안에 결제되거나 끝나는 구독이 있으면 메일로 알려줌 */
function dailyBrief() {
  var c = getConfig_();
  var today = new Date(); today.setHours(0, 0, 0, 0);
  var lines = [];
  readSubs_().forEach(function (s) {
    var end = s.endDate ? new Date(s.endDate) : null, next = s.nextDate ? new Date(s.nextDate) : null;
    var dd = function (d) { return Math.round((d.getTime() - today.getTime()) / 86400000); };
    var md = function (d) { return (d.getMonth() + 1) + '/' + d.getDate(); };
    var when = function (n) { return n === 0 ? '오늘' : n === 1 ? '내일' : n + '일 뒤'; };
    if (s.status === '해지예정' && end && dd(end) >= 0 && dd(end) <= 2) lines.push('⏳ ' + s.service + ' 구독이 ' + when(dd(end)) + '(' + md(end) + ') 끝나요.');
    else if (s.status === '활성' && next && dd(next) >= 0 && dd(next) <= 2) lines.push('💳 ' + s.service + ' ' + when(dd(next)) + '(' + md(next) + ') 결제 예정' + (s.amount ? ', ₩' + s.amount.toLocaleString() : '') + (s.note ? ', ' + s.note : ''));
  });
  if (!lines.length) return 0;
  MailApp.sendEmail(c.myEmail, '[우리집 가계부] 구독 알림 ' + lines.length + '건', lines.join('\n') + '\n\n가계부: ' + ScriptApp.getService().getUrl() + '?k=' + c.meKey);
  return lines.length;
}

/** 새 버전에서 추가된 자동 실행이 없으면 만들기 */
function ensureTriggers_() {
  if (props_().getProperty('TRIGGERS_V2')) return;
  var has = ScriptApp.getProjectTriggers().some(function (t) { return t.getHandlerFunction() === 'dailyBrief'; });
  if (!has) ScriptApp.newTrigger('dailyBrief').timeBased().everyDays(1).atHour(8).create();
  props_().setProperty('TRIGGERS_V2', '1');
}

/* 수집로그: 메일 원문 보관(가계부 점검·규칙 개선용) */
var logBuffer_ = [];
function appendLog_(row) { logBuffer_.push(row); }
function flushLog_() {
  if (!logBuffer_.length) return;
  var sh = ss_().getSheetByName(SHEET_LOG);
  sh.getRange(sh.getLastRow() + 1, 1, logBuffer_.length, LOG_HEADERS.length).setValues(logBuffer_);
  logBuffer_ = [];
  var extra = sh.getLastRow() - 1 - 1500;
  if (extra > 200) sh.deleteRows(2, extra);
}
function readLog_(n, resultFilter) {
  var sh = ss_().getSheetByName(SHEET_LOG);
  if (!sh || sh.getLastRow() < 2) return [];
  var cnt = Math.min(sh.getLastRow() - 1, 1500);
  var rows = sh.getRange(sh.getLastRow() - cnt + 1, 1, cnt, LOG_HEADERS.length).getValues().reverse();
  if (resultFilter) rows = rows.filter(function (r) { return String(r[4]).indexOf(resultFilter) === 0; });
  return rows.slice(0, n).map(function (r) {
    return { date: r[0], from: r[1], subject: r[2], body: r[3], result: r[4], id: r[5] };
  });
}

/* ───────────── 거래 저장 (중복제거·취소처리·자동분류·이동 짝찾기) ───────────── */

function isBankAccount_(account) {
  return /은행|뱅크|금고|신협|우체국|수협|농협(?!카드)|\d{3,}-|\*{2,}|·\d{3,}/.test(String(account || '')) && !/카드/.test(String(account || ''));
}

function isSavingsAcct_(a, c) { return !!(c && c.savingsRe && c.savingsRe.test(String(a || ''))); }

function autoCategory_(t, rules, c) {
  var text = String(t.merchant || '') + ' ' + String(t.counterparty || '');
  if (t.type === '수입' && isSavingsAcct_(t.account, c)) return '저축/투자';          // 저축 계좌로 들어온 돈
  if (t.type === '지출' && c && c.savingsRe && c.savingsRe.test(text)) return '저축/투자';  // 저축 계좌로 보낸 돈
  if (t.type === '지출' || t.type === '취소') {
    // 카드대금 = 통장에서 카드값이 빠져나간 것만 (영수증의 "신용카드 결제" 문구는 제외)
    if (isBankAccount_(t.account) && (/카드/.test(text) || /카드\s*(대금|값)|결제\s*대금|카드\s*출금/.test(String(t.raw || '').slice(0, 300)))) return '카드대금';
    if (c && c.ownNames.length && isBankAccount_(t.account) &&
        c.ownNames.some(function (n) { return text.indexOf(n) >= 0; })) return '내부이동';
  }
  if (t.type === '수입' && t.amount <= 10) return '내부이동';     // 1원 본인확인·계좌개설 입금
  if (t.type === '지출' && isBankAccount_(t.account) && /통장$/.test(String(t.counterparty || t.merchant).trim()) &&
      !/청약|적금|예금|저축/.test(text)) return '내부이동';     // 내 다른 통장으로 이동 (예: "뚜벅이통장")
  if (t.type === '수입' && c && c.ownNames.length &&
      c.ownNames.some(function (n) { return text.indexOf(n) >= 0; })) return '내부이동';
  return categorize(text, t.type, rules);
}

/** 자동 규칙 적용: 예) 최령기에게 50만원 보냄 → 「시어머니 월세」 주거/공과금 */
function applySmartRules_(t, c) {
  var text = String(t.merchant || '') + ' ' + String(t.counterparty || '') + ' ' + String(t.raw || '').slice(0, 300);
  for (var i = 0; i < (c.smartRules || []).length; i++) {
    var r = c.smartRules[i];
    if (r.type && r.type !== t.type) continue;
    if (r.amount && Number(r.amount) !== Number(t.amount)) continue;
    if (r.who && text.indexOf(r.who) < 0) continue;
    t.category = r.category;
    if (r.name) { t.counterparty = t.counterparty || t.merchant; t.merchant = r.name; }
    if (r.memo) t.memo = r.memo;
    return true;
  }
  return false;
}

function addTransaction_(t, meta) {
  ensureSheets_();
  applySmartRules_(t, getConfig_());
  var lock = LockService.getScriptLock();
  lock.waitLock(20000);
  try {
    var c = getConfig_();
    var sh = ss_().getSheetByName(SHEET_TX);
    var rows = sh.getLastRow() > 1 ? sh.getRange(2, 1, sh.getLastRow() - 1, TX_HEADERS.length).getValues() : [];
    var when = t.date instanceof Date ? t.date : new Date(t.date);
    var who = t.who || (meta.who === c.partner || meta.who === 'partner' || meta.who === '남편' ? c.partner : c.me);

    var timeless = t.dateFound === false;   // 시간이 없는 알림(토스 등) → 받은 시각 기준
    var me0 = { date: when.getTime(), reg: Date.now(), type: t.type, amount: t.amount, who: who, merchant: t.merchant,
      account: t.account || '', src: meta.source, timeless: timeless };
    for (var i = rows.length - 1; i >= 0 && i >= rows.length - 300; i--) {
      var r = rows[i];
      if (meta.sourceId && r[COL['소스ID']] === meta.sourceId) return { ok: false, reason: '이미 등록됨' };
      // 같은 결제가 통장 출금·카드·토스·카카오페이 알림/문자/메일로 여러 번 오는 경우 (직접입력은 제외)
      if (meta.source !== '직접입력' && r[COL['출처']] !== '직접입력' && sameTx_(me0, txKey_(r))) {
        mergeInto_(sh, rows, i, t);
        SpreadsheetApp.flush();
        return { ok: false, reason: '중복(다른 경로로 이미 등록)' };
      }
    }
    // 같은 문자가 1초 간격으로 두 경로(문자 수신, 메시지 앱 알림)로 오면 시트가 방금 쓴 줄을 아직 못 읽을 때가 있음 → 최근 등록을 따로 적어 두고 한 번 더 봄
    var recent = JSON.parse(props_().getProperty('RECENT_TX') || '[]').filter(function (x) { return Date.now() - x.reg < 30 * 60000; });
    if (meta.source !== '직접입력' && recent.some(function (x) { return (meta.sourceId && x.sid === meta.sourceId) || sameTx_(me0, x); }))
      return { ok: false, reason: '중복(다른 경로로 이미 등록)' };

    var category = t.category;
    if (!category && t.type === '취소') {
      for (var j = rows.length - 1; j >= 0; j--) {
        var o = rows[j];
        if (o[COL['구분']] === '지출' && Number(o[COL['금액']]) === t.amount &&
            String(o[COL['가맹점']]).slice(0, 3) === String(t.merchant).slice(0, 3)) { category = o[COL['카테고리']]; break; }
      }
    }
    category = category || autoCategory_(t, getRules_(), c);

    var row = [];
    row[COL['ID']] = 't' + Utilities.getUuid().replace(/-/g, '').slice(0, 9);   // 숫자로만 된 ID는 시트가 숫자로 바꿔버려서 글자로 시작
    row[COL['일시']] = when;
    row[COL['구분']] = t.type;
    row[COL['금액']] = t.amount;
    row[COL['가맹점']] = t.merchant;
    row[COL['카테고리']] = category;
    row[COL['누구']] = who;
    row[COL['결제수단']] = t.account || '';
    row[COL['출처']] = meta.source;
    row[COL['메모']] = t.memo || '';
    row[COL['원문']] = ((t.via ? '[' + t.via + '] ' : '') + String(t.raw || '')).slice(0, 1800);
    row[COL['소스ID']] = meta.sourceId || '';
    row[COL['등록시각']] = new Date();
    row[COL['잔액']] = t.balance || '';
    row[COL['상대']] = t.counterparty || '';
    row[COL['수정됨']] = t.category ? 'Y' : '';
    sh.appendRow(row);
    if (meta.source !== '직접입력') { me0.sid = meta.sourceId || ''; recent.push(me0); props_().setProperty('RECENT_TX', JSON.stringify(recent.slice(-40))); }
    // 법인카드는 회사 돈이라 처음 들어올 때 그 사람 전용(🔒)으로 자동 지정
    if (/법인/.test(String(row[COL['결제수단']])) && !privateOwner_(row[COL['결제수단']], c)) {
      var pm0 = JSON.parse(props_().getProperty('PRIVATE_ACCOUNTS') || '{}');
      pm0[row[COL['결제수단']]] = who; props_().setProperty('PRIVATE_ACCOUNTS', JSON.stringify(pm0));
    }
    var all = rows.concat([row]);
    if (!markPreauth_(sh, all, rows.length)) linkTransfer_(sh, all, rows.length);
    SpreadsheetApp.flush();     // 잠금 풀기 전에 시트에 써야 바로 뒤 알림이 중복을 알아봄
    bump_();
    return { ok: true, id: row[COL['ID']], type: t.type, amount: t.amount, merchant: t.merchant, category: row[COL['카테고리']] };
  } finally {
    lock.releaseLock();
  }
}

/** 시트 한 줄 → 중복 비교용 */
function txKey_(r) {
  var raw = String(r[COL['원문']] || '');
  return { date: new Date(r[COL['일시']]).getTime(), reg: new Date(r[COL['등록시각']]).getTime() || 0, type: r[COL['구분']],
    amount: Number(r[COL['금액']]), who: r[COL['누구']], merchant: String(r[COL['가맹점']]), account: String(r[COL['결제수단']] || ''),
    src: r[COL['출처']], timeless: raw ? !extractDateTime_(normalizeText_(raw)).found : false };
}

/**
 * 같은 결제를 다른 경로로 또 받은 것인지.
 *  - 체크카드 결제는 「통장 출금」+「카드 알림」+「토스 알림」+「카카오페이 톡」이 한꺼번에 옴 → 가게 이름이 달라도 같은 결제
 *  - 시간이 안 적힌 알림(토스)은 받은 시각끼리 비교
 */
function sameTx_(a, b) {
  if (a.amount !== b.amount || a.type !== b.type || a.who !== b.who) return false;
  var near = Math.abs(a.date - b.date) <= DUP_WINDOW_MS ||
    ((a.timeless || b.timeless) && a.src !== '메일' && b.src !== '메일' && a.reg && b.reg && Math.abs(a.reg - b.reg) <= DUP_WINDOW_MS);
  // 체크카드 승인과 연결 통장 출금처럼, 결제수단은 다르고 가게 이름이 똑같으면 30분까지 같은 돈으로 봄
  var fullA = String(a.merchant || '').replace(/\s/g, ''), fullB = String(b.merchant || '').replace(/\s/g, '');
  if (!near && a.account !== b.account && fullA.length >= 3 && fullA === fullB && Math.abs(a.date - b.date) <= 30 * 60000) near = true;
  if (!near) return false;
  var bankA = isBankAccount_(a.account), bankB = isBankAccount_(b.account);
  if (a.type !== '수입' && bankA !== bankB) return true;          // 통장 출금 ↔ 카드·페이 알림
  if (a.src !== b.src) return true;
  if (merchKey_(a.merchant) === merchKey_(b.merchant)) return true;
  // 같은 입금이 토스(「저축은행 계좌에 입금」)와 은행 문자(「애큐온저축은행 … 최령기」)로 따로 올 때: 통장 이름이 겹치고, 한쪽 이름이 비었거나 한쪽이 다른 쪽을 품으면 같은 돈
  var accA = String(a.account || '').replace(/\s/g, ''), accB = String(b.account || '').replace(/\s/g, '');
  var accSame = accA && accB && (accA.indexOf(accB) >= 0 || accB.indexOf(accA) >= 0);
  var mA = String(a.merchant || '').replace(/[\s()]/g, ''), mB = String(b.merchant || '').replace(/[\s()]/g, '');
  var vague = function (x) { return !x || x.length < 2 || /^(입금|출금|결제|승인|금액|보낸사람모름)$/.test(x); };
  if (accSame && (vague(mA) || vague(mB) || mA.indexOf(mB) >= 0 || mB.indexOf(mA) >= 0)) return true;
  // 토스 「하나 계좌에 85,716원 입금됐어요」(보낸 사람 없음, 통장 「하나」) ↔ 하나은행 문자(통장 「·07507」처럼 번호만): 한쪽이 보낸 사람을 모르고 다른 쪽 통장이 번호뿐이면 같은 돈
  var numOnly = function (x) { return /^[·*\-\d]+$/.test(x) && /\d{3,}/.test(x); };
  return (vague(mA) && numOnly(accB)) || (vague(mB) && numOnly(accA));
}
function merchKey_(m) { return String(m || '').replace(/^\(?(주|주식회사|유|㈜)\)?\s*/, '').replace(/\s/g, '').slice(0, 2); }
/** 같은 결제의 두 이름 중 더 많은 걸 알려주는 쪽 (예: 「카카오」 vs 「카카오구독료」 → 카카오구독료) */
function betterName_(a, b) {
  a = cleanMerchant_(a); b = cleanMerchant_(b);
  if (badMerchant_(a)) return b; if (badMerchant_(b)) return a;
  var na = a.replace(/\s/g, ''), nb = b.replace(/\s/g, '');
  if (nb.length > na.length && nb.indexOf(na) >= 0) return b;
  return a;
}
function badMerchant_(m) { return !m || /^(금액|\(알 수 없음\)|결제|승인|\(입금\)|보낸 사람 모름)$/.test(String(m).trim()); }

/** 중복으로 온 알림의 좋은 정보(통장 잔액·정확한 시각·제대로 된 가게 이름)를 이미 있는 줄에 합침 */
function mergeInto_(sh, rows, i, t) {
  var r = rows[i], ch = false;
  var newBank = isBankAccount_(t.account), oldBank = isBankAccount_(r[COL['결제수단']]);
  if (newBank && !oldBank) {
    r[COL['결제수단']] = t.account; if (t.balance) r[COL['잔액']] = t.balance;
    if (t.date instanceof Date && t.dateFound !== false) r[COL['일시']] = t.date;
    ch = true;
  } else if (newBank && oldBank && t.balance && !r[COL['잔액']]) { r[COL['잔액']] = t.balance; ch = true; }
  // 같은 결제로 온 알림 원문을 모두 남겨둠 (거래를 누르면 그대로 보임)
  var raw = String(t.raw || '').trim(), cur = String(r[COL['원문']] || '');
  if (raw && cur.replace(/\s/g, '').indexOf(raw.replace(/\s/g, '')) < 0) {
    r[COL['원문']] = (cur + '\n\n' + (t.via ? '[' + t.via + '] ' : '') + raw).slice(0, 6000); ch = true;
  }
  if (r[COL['수정됨']] !== 'Y') {
    var nm = betterName_(r[COL['가맹점']], t.merchant);
    if (nm && nm !== r[COL['가맹점']]) {
      // 이름이 더 자세해지면 분류도 다시 (이전 이름으로 자동 분류된 경우만)
      var rules = getRules_(), cat = categorize(nm, r[COL['구분']], rules);
      if (cat !== '미분류' && (!r[COL['카테고리']] || r[COL['카테고리']] === categorize(String(r[COL['가맹점']]), r[COL['구분']], rules))) r[COL['카테고리']] = cat;
      r[COL['가맹점']] = nm; ch = true;
    }
  }
  if (ch) sh.getRange(i + 2, 1, 1, TX_HEADERS.length).setValues([r.slice(0, TX_HEADERS.length).map(function (v) { return v === undefined ? '' : v; })]);
}

/** 택시 등 선결제: 같은 통장·같은 가게·같은 금액의 출금 → 입금(1시간 이내) = 승인 후 취소. 둘 다 실제 돈 안 씀 */
function markPreauth_(sh, rows, idx) {
  var a = rows[idx];
  if (a[COL['연결']] || a[COL['수정됨']] === 'Y' || (a[COL['구분']] !== '수입' && a[COL['구분']] !== '지출')) return false;
  if (!isBankAccount_(a[COL['결제수단']])) return false;
  var want = a[COL['구분']] === '지출' ? '수입' : '지출', ta = new Date(a[COL['일시']]).getTime();
  var ka = String(a[COL['가맹점']]).replace(/\s/g, '');
  if (ka.length < 3) return false;
  for (var i = rows.length - 1; i >= 0; i--) {
    if (i === idx) continue;
    var b = rows[i];
    if (b[COL['연결']] || b[COL['수정됨']] === 'Y' || b[COL['구분']] !== want || Number(b[COL['금액']]) !== Number(a[COL['금액']])) continue;
    if (b[COL['결제수단']] !== a[COL['결제수단']] || String(b[COL['가맹점']]).replace(/\s/g, '') !== ka) continue;
    if (Math.abs(new Date(b[COL['일시']]).getTime() - ta) > PAIR_WINDOW_MS) continue;
    var pair = String(b[COL['ID']]) + '⟲' + String(a[COL['ID']]);
    [[a, idx], [b, i]].forEach(function (x) {
      x[0][COL['카테고리']] = '내부이동'; x[0][COL['연결']] = pair; x[0][COL['메모']] = x[0][COL['메모']] || '선결제 후 바로 취소됨 (실제 지출 아님)';
      sh.getRange(x[1] + 2, COL['카테고리'] + 1).setValue('내부이동');
      sh.getRange(x[1] + 2, COL['연결'] + 1).setValue(pair);
      sh.getRange(x[1] + 2, COL['메모'] + 1).setValue(x[0][COL['메모']]);
    });
    return true;
  }
  return false;
}

/**
 * 같은 금액의 출금↔입금(1시간 이내, 둘 다 통장)을 한 쌍으로 묶고 성격을 정합니다.
 *  - 저축 계좌로 입금    → 입금 쪽 「저축/투자」, 출금 쪽 「내부이동」 (저축은 한 번만 계산)
 *  - 공용 → 개인 계좌   → 공용 쪽 「용돈/기타」(용돈 지급), 개인 쪽 「내부이동」
 *  - 개인 → 공용 계좌   → 공용 쪽 「기타수입」(생활비 입금), 개인 쪽 「내부이동」
 *  - 그 외 내 통장끼리  → 둘 다 「내부이동」
 */
function linkTransfer_(sh, rows, idx) {
  var a = rows[idx];
  if (a[COL['연결']] || (a[COL['구분']] !== '지출' && a[COL['구분']] !== '수입')) return false;
  if (!isBankAccount_(a[COL['결제수단']]) || a[COL['수정됨']] === 'Y' || a[COL['카테고리']] === '카드대금') return false;
  var c = getConfig_();
  var want = a[COL['구분']] === '지출' ? '수입' : '지출';
  var ta = new Date(a[COL['일시']]).getTime();
  for (var i = rows.length - 1; i >= 0; i--) {
    if (i === idx) continue;
    var b = rows[i];
    if (b[COL['연결']] || b[COL['구분']] !== want || Number(b[COL['금액']]) !== Number(a[COL['금액']])) continue;
    if (!isBankAccount_(b[COL['결제수단']]) || b[COL['수정됨']] === 'Y' || b[COL['카테고리']] === '카드대금') continue;
    if (b[COL['결제수단']] === a[COL['결제수단']]) continue;
    if (Math.abs(new Date(b[COL['일시']]).getTime() - ta) > PAIR_WINDOW_MS) continue;
    var out = a[COL['구분']] === '지출' ? { r: a, i: idx } : { r: b, i: i };
    var inn = a[COL['구분']] === '지출' ? { r: b, i: i } : { r: a, i: idx };
    var outPriv = !!privateOwner_(out.r[COL['결제수단']], c), inPriv = !!privateOwner_(inn.r[COL['결제수단']], c);
    var catOut = '내부이동', catIn = '내부이동';
    if (isSavingsAcct_(inn.r[COL['결제수단']], c) && !isSavingsAcct_(out.r[COL['결제수단']], c)) catIn = '저축/투자';
    else if (isSavingsAcct_(out.r[COL['결제수단']], c) && !isSavingsAcct_(inn.r[COL['결제수단']], c)) catIn = '저축인출';   // 저축통장에서 꺼내 씀
    else if (inPriv && !outPriv) catOut = '용돈/기타';
    else if (outPriv && !inPriv) catIn = '기타수입';
    var pair = String(out.r[COL['ID']]) + '↔' + String(inn.r[COL['ID']]);
    [[out, catOut], [inn, catIn]].forEach(function (x) {
      x[0].r[COL['카테고리']] = x[1]; x[0].r[COL['연결']] = pair;
      sh.getRange(x[0].i + 2, COL['카테고리'] + 1).setValue(x[1]);
      sh.getRange(x[0].i + 2, COL['연결'] + 1).setValue(pair);
    });
    return true;
  }
  return false;
}

/** 재분석 뒤 같아진 중복 거래 삭제 (사용자가 고친 거래·직접입력은 건드리지 않음) */
function dedupeAll_() {
  var sh = ss_().getSheetByName(SHEET_TX);
  if (sh.getLastRow() < 3) return 0;
  var rows = sh.getRange(2, 1, sh.getLastRow() - 1, TX_HEADERS.length).getValues();
  var keys = rows.map(txKey_), del = {};
  for (var i = 0; i < rows.length; i++) {
    if (del[i] || rows[i][COL['출처']] === '직접입력') continue;
    for (var j = 0; j < i; j++) {
      if (del[j] || rows[j][COL['출처']] === '직접입력' || !sameTx_(keys[i], keys[j])) continue;
      // 남길 줄: 직접 고친 것 > 통장(잔액 있음) > 먼저 들어온 것
      var ei = rows[i][COL['수정됨']] === 'Y', ej = rows[j][COL['수정됨']] === 'Y';
      if (ei && ej) continue;
      var keep = j, drop = i;
      if (ei || (!ej && isBankAccount_(keys[i].account) && !isBankAccount_(keys[j].account))) { keep = i; drop = j; }
      var d = rows[drop];
      mergeInto_(sh, rows, keep, { account: d[COL['결제수단']], balance: d[COL['잔액']], merchant: d[COL['가맹점']], raw: d[COL['원문']],
        date: new Date(d[COL['일시']]), dateFound: !keys[drop].timeless });
      del[drop] = true;
      if (drop === i) break;
    }
  }
  var list = Object.keys(del).map(Number).sort(function (x, y) { return y - x; });
  list.forEach(function (i) { sh.deleteRow(i + 2); });
  return list.length;
}

/** 수집로그의 원래 알림을 다시 읽어, 이미 있는 거래에 빠진 정보(통장·잔액·자세한 이름)만 채움. 새 거래는 안 만듦 */
function replayMerge_(since) {
  var c = getConfig_(), lg = ss_().getSheetByName(SHEET_LOG), sh = ss_().getSheetByName(SHEET_TX);
  var logs = lg.getRange(2, 1, lg.getLastRow() - 1, LOG_HEADERS.length).getValues();
  var rows = sh.getRange(2, 1, sh.getLastRow() - 1, TX_HEADERS.length).getValues(), n = 0;
  logs.forEach(function (l) {
    if (new Date(l[0]) < since || String(l[1]).indexOf('앱:') !== 0 || !/^(등록|중복)/.test(String(l[4]))) return;
    var t = parseMessage(String(l[3]), { fx: getFx_(), now: new Date(l[0]) });
    if (!t) return;
    var app = /^앱:(.*?) \//.exec(String(l[1]));
    if (!t.account && app) t.account = app[1];
    if (app) t.via = app[1];
    var w = String(l[1]).split(' / ')[1] || '';
    var who = (w === c.partner || w === 'partner' || w === '남편') ? c.partner : c.me;
    var k = { date: t.date.getTime(), reg: new Date(l[0]).getTime(), type: t.type, amount: t.amount, who: who, merchant: t.merchant,
      account: t.account || '', src: '알림', timeless: t.dateFound === false };
    for (var i = rows.length - 1; i >= 0; i--) {
      if (rows[i][COL['출처']] === '직접입력' || !sameTx_(k, txKey_(rows[i]))) continue;
      var before = rows[i].join('|'); mergeInto_(sh, rows, i, t); if (rows[i].join('|') !== before) n++;
      break;
    }
  });
  if (n) bump_();
  return n;
}

/** 자동 규칙을 이미 들어온 거래에도 적용 (직접 고친 거래는 그대로) */
function applyRulesAll_() {
  var sh = ss_().getSheetByName(SHEET_TX), c = getConfig_();
  if (sh.getLastRow() < 2) return 0;
  var rows = sh.getRange(2, 1, sh.getLastRow() - 1, TX_HEADERS.length).getValues(), n = 0;
  rows.forEach(function (r, i) {
    if (r[COL['수정됨']] === 'Y' || r[COL['출처']] === '직접입력') return;
    var t = { type: r[COL['구분']], amount: Number(r[COL['금액']]), merchant: String(r[COL['가맹점']]), counterparty: String(r[COL['상대']] || ''),
      raw: String(r[COL['원문']] || ''), memo: String(r[COL['메모']] || '') };
    if (!applySmartRules_(t, c)) return;
    r[COL['가맹점']] = t.merchant; r[COL['상대']] = t.counterparty; r[COL['카테고리']] = t.category; r[COL['메모']] = t.memo; r[COL['수정됨']] = 'Y';
    sh.getRange(i + 2, 1, 1, TX_HEADERS.length).setValues([r]); n++;
  });
  return n;
}

function relinkAll_() {
  var sh = ss_().getSheetByName(SHEET_TX);
  if (sh.getLastRow() < 2) return 0;
  var rows = sh.getRange(2, 1, sh.getLastRow() - 1, TX_HEADERS.length).getValues();
  var n = 0;
  for (var p = 0; p < rows.length; p++) if (markPreauth_(sh, rows, p)) n++;
  for (var i = 0; i < rows.length; i++) if (linkTransfer_(sh, rows, i)) n++;
  // 저축으로 보냈던 돈이 같은 통장으로 다시 들어오면(해지·인출) 「저축인출」
  for (var j = 0; j < rows.length; j++) {
    var r = rows[j];
    if (r[COL['구분']] !== '수입' || r[COL['수정됨']] === 'Y' || r[COL['연결']] || r[COL['카테고리']] === '저축인출' || r[COL['카테고리']] === '월급') continue;
    for (var k = rows.length - 1; k >= 0; k--) {
      var o = rows[k];
      if (o[COL['구분']] === '지출' && o[COL['카테고리']] === '저축/투자' && Number(o[COL['금액']]) === Number(r[COL['금액']]) &&
          o[COL['결제수단']] === r[COL['결제수단']] && new Date(r[COL['일시']]) > new Date(o[COL['일시']]) &&
          new Date(r[COL['일시']]) - new Date(o[COL['일시']]) < 3 * 86400000 && !o[COL['연결']]) {
        r[COL['카테고리']] = '저축인출'; r[COL['연결']] = String(o[COL['ID']]) + '↩' + String(r[COL['ID']]); o[COL['연결']] = r[COL['연결']];
        sh.getRange(j + 2, COL['카테고리'] + 1).setValue('저축인출');
        sh.getRange(j + 2, COL['연결'] + 1).setValue(r[COL['연결']]);
        sh.getRange(k + 2, COL['연결'] + 1).setValue(r[COL['연결']]);
        n++; break;
      }
    }
  }
  return n;
}

function getRules_() {
  var sh = ss_().getSheetByName(SHEET_RULES);
  if (!sh || sh.getLastRow() < 2) return [];
  return sh.getRange(2, 1, sh.getLastRow() - 1, 2).getValues().filter(function (r) { return r[0] && r[1]; });
}

function bump_() { props_().setProperty('VERSION', String(Date.now())); }

/* ───────────── 대시보드 API (google.script.run) ───────────── */

/** @return {null|{role:'shared'|'me'|'partner', name:string}} */
function viewerOf_(key) {
  var c = getConfig_();
  if (!key) return null;
  if (key === c.viewKey) return { role: 'shared', name: '' };
  if (key === c.meKey) return { role: 'me', name: c.me };
  if (key === c.partnerKey) return { role: 'partner', name: c.partner };
  return null;
}

/**
 * 링크 하나로 쓰기: 공용 링크에서 「나 / 남편」을 고르고 4자리 비밀번호를 넣으면 그 사람 개인 키를 돌려줌.
 * 처음 고를 때 넣은 번호가 그 사람 비밀번호가 됨. 5번 틀리면 10분 잠금.
 */
function apiUnlock(key, role, pin) {
  auth_(key);
  if (role === 'shared') return { key: getConfig_().viewKey, name: '공용' };
  role = role === 'partner' ? 'partner' : 'me';
  pin = String(pin || '').replace(/\D/g, '');
  if (pin.length < 4) throw new Error('비밀번호는 숫자 4자리 이상이에요');
  var c = getConfig_(), pp = props_(), cache = CacheService.getScriptCache();
  var lockKey = 'pinfail_' + role, fails = Number(cache.get(lockKey) || 0);
  if (fails >= 5) throw new Error('너무 많이 틀렸어요. 10분 뒤에 다시 해 주세요');
  var prop = role === 'me' ? 'PIN_ME' : 'PIN_PARTNER';
  var salt = pp.getProperty('PIN_SALT'); if (!salt) { salt = Utilities.getUuid(); pp.setProperty('PIN_SALT', salt); }
  var h = Utilities.base64Encode(Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, salt + ':' + role + ':' + pin));
  var saved = pp.getProperty(prop);
  if (!saved) { pp.setProperty(prop, h); }
  else if (saved !== h) { cache.put(lockKey, String(fails + 1), 600); throw new Error('비밀번호가 달라요'); }
  cache.remove(lockKey);
  return { key: role === 'me' ? c.meKey : c.partnerKey, name: role === 'me' ? c.me : c.partner, first: !saved };
}

function auth_(key) {
  var v = viewerOf_(key);
  if (!v) throw new Error('권한 없음');
  return v;
}

/** 개인 결제수단 거래는 주인에게만 보임 */
/** 개인 결제수단 주인 찾기: 이름이 같거나, "·40307"처럼 계좌 끝자리가 같으면 같은 계좌로 봄 */
function privateOwner_(account, c) {
  account = String(account || '');
  if (c.privateAccounts[account]) return c.privateAccounts[account];
  for (var k in c.privateAccounts) {
    var tail = /·\s*(\d{4,6})$/.exec(k);
    if (tail && account.indexOf(tail[1]) >= 0) return c.privateAccounts[k];
  }
  return '';
}

function canSee_(viewer, account, c) {
  var owner = privateOwner_(account, c);
  return !owner || owner === viewer.name;
}

function findRow_(sh, id) {
  var ids = sh.getRange(2, COL['ID'] + 1, sh.getLastRow() - 1, 1).getValues();
  for (var i = 0; i < ids.length; i++) if (String(ids[i][0]) === String(id)) return i + 2;
  return -1;
}

function assertCanSee_(viewer, sh, row, c) {
  if (row < 0) throw new Error('거래를 찾을 수 없음');
  if (!canSee_(viewer, String(sh.getRange(row, COL['결제수단'] + 1).getValue()), c)) throw new Error('거래를 찾을 수 없음');
}

/** 결제수단을 나만 보기로/공용으로 */
function apiSetPrivate(key, account, on) {
  var v = auth_(key);
  if (v.role === 'shared') throw new Error('개인 링크에서만 바꿀 수 있어요');
  var p = props_();
  var map = JSON.parse(p.getProperty('PRIVATE_ACCOUNTS') || '{}');
  if (map[account] && map[account] !== v.name) throw new Error('다른 사람의 개인 항목이에요');
  if (on) map[account] = v.name; else delete map[account];
  p.setProperty('PRIVATE_ACCOUNTS', JSON.stringify(map));
  bump_();
  return true;
}

function apiVersion(key) {
  auth_(key);
  return props_().getProperty('VERSION') || '0';
}

var ALL_CATEGORIES = ['식비', '카페/간식', '장보기', '편의점', '온라인쇼핑', '교통', '자동차', '주거/공과금', '통신', '구독',
  '의료/건강', '생활/쇼핑', '문화/여가', '교육', '경조사/선물', '반려동물', '보험/금융', '용돈/기타', '미분류',
  '저축/투자', '저축인출', '카드대금', '내부이동', '월급', '이자/환급', '기타수입'];

/** 최근 13개월 거래 + 예산 + 설정 */
function apiLoad(key) {
  var viewer = auth_(key);
  ensureSheets_();
  var c = getConfig_();
  var ss = ss_();
  var sh = ss.getSheetByName(SHEET_TX);
  var since = new Date(); since.setMonth(since.getMonth() - 13); since.setDate(1);
  var rows = sh.getLastRow() > 1 ? sh.getRange(2, 1, sh.getLastRow() - 1, TX_HEADERS.length).getValues() : [];
  var photoIds = photoIdSet_();
  var txs = rows.filter(function (r) {
    return r[COL['ID']] && new Date(r[COL['일시']]) >= since && canSee_(viewer, String(r[COL['결제수단']]), c);
  }).map(function (r) {
    return {
      priv: !!privateOwner_(r[COL['결제수단']], c),
      id: String(r[COL['ID']]), date: new Date(r[COL['일시']]).toISOString(), type: r[COL['구분']], amount: Number(r[COL['금액']]) || 0,
      merchant: String(r[COL['가맹점']]), category: String(r[COL['카테고리']]), who: String(r[COL['누구']]),
      account: String(r[COL['결제수단']]), source: String(r[COL['출처']]), memo: String(r[COL['메모']]),
      balance: r[COL['잔액']] === '' ? null : Number(r[COL['잔액']]), counterparty: String(r[COL['상대']] || ''),
      raw: String(r[COL['원문']] || '').slice(0, 160), link: String(r[COL['연결']] || ''), photo: !!photoIds[String(r[COL['ID']])]
    };
  });
  var bsh = ss.getSheetByName(SHEET_BUDGET);
  var budgets = {};
  if (bsh && bsh.getLastRow() > 1) bsh.getRange(2, 1, bsh.getLastRow() - 1, 2).getValues().forEach(function (r) { if (r[0]) budgets[r[0]] = Number(r[1]) || 0; });
  return {
    txs: txs, budgets: budgets, me: c.me, partner: c.partner, ownNames: c.ownNames,
    excludedAccounts: c.excludedAccounts,
    viewer: viewer.role, viewerName: viewer.name,
    // 크롬에서 앱을 여는 intent 링크 (ledgersync://setup?...)
    iosLink: 'https://aeongdoyeon.github.io/EtherEdit/#u=' + encodeURIComponent(ScriptApp.getService().getUrl()) + '&k=' + c.viewKey,
    execUrl: viewer.role === 'shared' ? '' : ScriptApp.getService().getUrl(),
    appLink: viewer.role === 'shared' ? '' : 'intent://setup?url=' + encodeURIComponent(ScriptApp.getService().getUrl()) +
      '&key=' + c.hookKey + '&who=' + encodeURIComponent(viewer.role === 'partner' ? '남편' : '나') +
      '#Intent;scheme=ledgersync;package=com.ourhome.ledger;end',
    privateAccounts: Object.keys(c.privateAccounts).filter(function (a) { return c.privateAccounts[a] === viewer.name; }),
    aliases: c.aliases,
    subs: viewer.role === 'me' ? readSubs_() : [],
    subsOff: subsOff_(viewer, txs),
    // 비서 설정 (집·회사·출퇴근·브리핑 시간) — 본인 화면에만
    assist: viewer.role === 'me' ? JSON.parse(props_().getProperty('ASSIST') || 'null') : null,
    assistToken: viewer.role === 'me' ? assistToken_() : '',
    assistLast: viewer.role === 'me' ? Number(props_().getProperty('ASSIST_LAST') || 0) : 0,
    assistTail: viewer.role === 'me' ? readAssistMsgs_(8).map(function (m) { return { at: m.at, r: m.r }; }) : [],
    assistPair: viewer.role === 'me' ? pairPending_() : null,
    notices: readNotices_(),
    fixedManual: c.fixedManual,
    recurStop: c.recurStop,
    cards: c.cards,
    cycleStart: c.cycleStart, savingsGoal: c.savingsGoal, goalAccount: c.goalAccount,
    accounts: c.accounts.filter(function (a) { return !a.owner || a.owner === viewer.name; }),
    balances: (function () {
      var b = {}; c.accounts.forEach(function (a) { if ((!a.owner || a.owner === viewer.name) && c.balances[a.name]) b[a.name] = c.balances[a.name]; });
      // 「잔액만 공유」 계좌(예: 법인카드): 내역은 주인만 보지만, 문자에 온 마지막 잔액은 모두에게 알려줌
      c.accounts.forEach(function (a) {
        if (!a.balanceOnly || (a.owner && a.owner !== viewer.name)) return;
        var re; try { re = new RegExp(a.match); } catch (e) { return; }
        var best = null;
        rows.forEach(function (r) {
          var bal = r[COL['잔액']]; if (bal === '' || bal == null || !re.test(String(r[COL['결제수단']]))) return;
          var d = new Date(r[COL['일시']]); if (!best || d > best.d) best = { d: d, v: Number(bal) };
        });
        if (best && (!b[a.name] || best.d > new Date(b[a.name].at))) b[a.name] = { amount: best.v, at: best.d.toISOString(), sms: true };
      });
      return b;
    })(),
    categories: ALL_CATEGORIES,
    version: props_().getProperty('VERSION') || '0',
    lastScan: Number(props_().getProperty('LAST_GMAIL_SCAN') || 0) * 1000
  };
}

function apiRaw(key, id) {
  var v = auth_(key);
  var sh = ss_().getSheetByName(SHEET_TX);
  var row = findRow_(sh, id);
  assertCanSee_(v, sh, row, getConfig_());
  return String(sh.getRange(row, COL['원문'] + 1).getValue());
}

/** 수정. 카테고리를 바꾸면 그 가맹점 규칙을 학습하고 같은 가맹점 거래에도 적용 */
function apiUpdate(key, id, patch) {
  var viewer = auth_(key);
  var lock = LockService.getScriptLock(); lock.waitLock(20000);
  try {
    var sh = ss_().getSheetByName(SHEET_TX);
    var data = sh.getRange(2, 1, sh.getLastRow() - 1, TX_HEADERS.length).getValues();
    var idx = -1;
    for (var i = 0; i < data.length; i++) if (String(data[i][COL['ID']]) === String(id)) { idx = i; break; }
    if (idx < 0) throw new Error('거래를 찾을 수 없음');
    assertCanSee_(viewer, sh, idx + 2, getConfig_());
    var map = { category: '카테고리', who: '누구', memo: '메모', merchant: '가맹점', amount: '금액', type: '구분', account: '결제수단', date: '일시' };
    Object.keys(patch).forEach(function (k) {
      if (map[k]) sh.getRange(idx + 2, COL[map[k]] + 1).setValue(k === 'amount' ? Number(patch[k]) : k === 'date' ? new Date(patch[k]) : patch[k]);
    });
    if (patch.amount || patch.date) sh.getRange(idx + 2, COL['수정됨'] + 1).setValue('Y');
    if (patch.category) {
      sh.getRange(idx + 2, COL['수정됨'] + 1).setValue('Y');
      var merchant = String(patch.merchant || data[idx][COL['가맹점']]).trim();
      // 계좌번호처럼 매번 같은 글자가 아닌 이름은 학습하지 않음
      // 계좌번호·가족 이름(본인 이체)은 매번 의미가 달라서 학습하지 않음
      var cfg = getConfig_();
      var ownName = cfg.ownNames.some(function (n) { return merchant.indexOf(n) >= 0; });
      if (patch.learn !== false && !ownName && merchant && merchant !== '(알 수 없음)' && !/\d{3,}-/.test(merchant) && patch.category !== '내부이동') {
        learnRule_(merchant, patch.category);
        if (patch.applyAll !== false) {
          for (var j = 0; j < data.length; j++) {
            if (j !== idx && String(data[j][COL['가맹점']]).trim() === merchant && data[j][COL['카테고리']] !== patch.category && data[j][COL['수정됨']] !== 'Y') {
              sh.getRange(j + 2, COL['카테고리'] + 1).setValue(patch.category);
            }
          }
        }
      }
    }
    bump_();
    return true;
  } finally { lock.releaseLock(); }
}

/* ───────────── 사진 (영수증·산 물건) : 시트 「사진」에 나눠 저장 (드라이브 권한 없이) ───────────── */
var SHEET_PHOTO = '사진', PHOTO_CHUNK = 45000;
function photoSheet_() {
  var ss = ss_(), sh = ss.getSheetByName(SHEET_PHOTO);
  if (!sh) { sh = ss.insertSheet(SHEET_PHOTO); sh.getRange(1, 1, 1, 3).setValues([['거래ID', '저장시각', '사진(나눠 저장)']]); sh.hideSheet(); }
  return sh;
}
function photoIdSet_() {
  var sh = ss_().getSheetByName(SHEET_PHOTO), set = {};
  if (sh && sh.getLastRow() > 1) sh.getRange(2, 1, sh.getLastRow() - 1, 1).getValues().forEach(function (r) { if (r[0]) set[String(r[0])] = 1; });
  return set;
}
function photoRow_(sh, id) {
  if (sh.getLastRow() < 2) return -1;
  var ids = sh.getRange(2, 1, sh.getLastRow() - 1, 1).getValues();
  for (var i = 0; i < ids.length; i++) if (String(ids[i][0]) === String(id)) return i + 2;
  return -1;
}
/** dataUrl: 'data:image/jpeg;base64,...' (폰에서 줄여서 보냄). 빈 값이면 사진 삭제 */
function apiPhotoSet(key, id, dataUrl) {
  var v = auth_(key), sh = ss_().getSheetByName(SHEET_TX);
  assertCanSee_(v, sh, findRow_(sh, id), getConfig_());
  var lock = LockService.getScriptLock(); lock.waitLock(20000);
  try {
    var ps = photoSheet_(), row = photoRow_(ps, id);
    if (row > 0) ps.deleteRow(row);
    if (dataUrl) {
      if (String(dataUrl).length > 1200000) throw new Error('사진이 너무 커요');
      var parts = []; for (var i = 0; i < dataUrl.length; i += PHOTO_CHUNK) parts.push(dataUrl.slice(i, i + PHOTO_CHUNK));
      ps.getRange(ps.getLastRow() + 1, 1, 1, 2 + parts.length).setValues([[String(id), new Date()].concat(parts)]);
    }
    bump_();
    return true;
  } finally { lock.releaseLock(); }
}
function apiPhotoGet(key, id) {
  var v = auth_(key), sh = ss_().getSheetByName(SHEET_TX);
  assertCanSee_(v, sh, findRow_(sh, id), getConfig_());
  var ps = ss_().getSheetByName(SHEET_PHOTO); if (!ps) return '';
  var row = photoRow_(ps, id); if (row < 0) return '';
  return ps.getRange(row, 3, 1, Math.max(1, ps.getLastColumn() - 2)).getValues()[0].join('');
}

/* ───────────── 폰 사용 패턴 (본인 폰에서 「사용 정보 접근」을 켠 경우만) ─────────────
 * 날짜·앱별: 사용 시간(분), 연 횟수, 시간대별 연 횟수(0~23시). 숨긴 시트 「폰사용」, 본인만 봄 */
var SHEET_PHONE = '폰사용';
function savePhoneUsage_(body) {
  if (props_().getProperty('PHONE_PAUSE')) return { ok: true, saved: 0, paused: true };   // 도연님이 잠깐 멈춤
  var c = getConfig_(), who = (body.who === c.partner || body.who === '남편' || body.who === 'partner') ? c.partner : c.me;
  var ss = ss_(), sh = ss.getSheetByName(SHEET_PHONE);
  if (!sh) { sh = ss.insertSheet(SHEET_PHONE); sh.getRange(1, 1, 1, 7).setValues([['날짜', '누구', '패키지', '앱', '사용분', '연횟수', '시간대']]); sh.hideSheet(); }
  var lock = LockService.getScriptLock(); lock.waitLock(20000);
  try {
    var rows = sh.getLastRow() > 1 ? sh.getRange(2, 1, sh.getLastRow() - 1, 7).getValues() : [];
    var dkey = function (v) { return v instanceof Date ? Utilities.formatDate(v, 'Asia/Seoul', 'yyyy-MM-dd') : String(v); };
    var idx = {}; rows.forEach(function (r, i) { r[0] = dkey(r[0]); idx[r[0] + '|' + r[1] + '|' + r[2]] = i; });
    var add = [];
    (body.days || []).forEach(function (d) {
      (d.apps || []).forEach(function (a) {
        var row = [String(d.date), who, String(a.pkg), String(a.label || a.pkg).slice(0, 40), Math.round(a.min || 0), a.opens || 0, JSON.stringify(a.hours || [])];
        var k = row[0] + '|' + who + '|' + row[2];
        if (k in idx) rows[idx[k]] = row; else add.push(row);
      });
    });
    if (rows.length) sh.getRange(2, 1, rows.length, 7).setValues(rows);
    if (add.length) sh.getRange(sh.getLastRow() + 1, 1, add.length, 7).setValues(add);
    return { ok: true, saved: add.length };
  } finally { lock.releaseLock(); }
}
// 폰이 앱 이름을 못 알려줄 때(안드로이드 11+ 앱 목록 제한) 대신 쓰는 이름
var PKG_NAMES = { 'com.instagram.android': '인스타그램', 'com.anthropic.claude': 'Claude', 'com.google.android.youtube': '유튜브',
  'com.android.chrome': '크롬', 'com.nhn.android.nmap': '네이버 지도', 'com.kakao.talk': '카카오톡', 'com.nhn.android.search': '네이버',
  'com.coupang.mobile': '쿠팡', 'viva.republica.toss': '토스', 'com.kbstar.kbbank': 'KB스타뱅킹', 'com.hanabank.ebk.channel.android.hananbank': '하나원큐',
  'com.hanaskcard.paycla': '하나Pay', 'com.shcard.smartpay': '신한 SOL페이', 'com.kakaobank.channel': '카카오뱅크', 'com.kakaopay.app': '카카오페이',
  'com.sampleapp': '배달의민족', 'com.baemin': '배달의민족', 'com.fineapp.yogiyo': '요기요', 'com.coupang.mobile.eats': '쿠팡이츠',
  'com.netflix.mediaclient': '넷플릭스', 'com.google.android.gm': 'Gmail', 'com.google.android.apps.photos': '구글 포토',
  'com.samsung.android.messaging': '메시지', 'com.google.android.apps.messaging': '메시지', 'com.lguplus.smartotp': 'U+ 스마트OTP',
  'com.alphainventor.filemanager': '파일 관리자', 'com.google.android.documentsui': '파일', 'com.sec.android.app.camera': '카메라',
  'com.samsung.android.app.notes': '삼성 노트', 'com.nhn.android.webtoon': '네이버 웹툰', 'com.ss.android.ugc.trill': '틱톡', 'com.twitter.android': 'X(트위터)',
  'com.musinsa.store': '무신사', 'com.kurly.delivery': '컬리', 'com.ssg.serviceapp.android.egiftcertificate': 'SSG', 'com.ourhome.ledger': '우리집 가계부' };

/** 앱 안 활동 (네이버 지도 검색어·길안내 시작 등). 숨긴 시트 「앱활동」 */
var SHEET_ACT = '앱활동';
function wipePhone_(since, who) {
  var from = new Date(since + 'T00:00:00+09:00').getTime(), out = {};
  [[SHEET_PHONE, 7], [SHEET_ACT, 6]].forEach(function (x) {
    var sh = ss_().getSheetByName(x[0]); if (!sh || sh.getLastRow() < 2) { out[x[0]] = 0; return; }
    var rows = sh.getRange(2, 1, sh.getLastRow() - 1, x[1]).getValues();
    var keep = rows.filter(function (r) {
      var t = r[0] instanceof Date ? r[0].getTime() : new Date(String(r[0]) + (x[0] === SHEET_PHONE ? 'T00:00:00+09:00' : '')).getTime();
      return !(r[1] === who && t >= from);
    });
    out[x[0]] = rows.length - keep.length;
    if (out[x[0]]) { sh.getRange(2, 1, rows.length, x[1]).clearContent(); if (keep.length) sh.getRange(2, 1, keep.length, x[1]).setValues(keep); }
  });
  return out;
}
function saveAppEvents_(body) {
  if (props_().getProperty('PHONE_PAUSE')) return { ok: true, saved: 0, paused: true };
  // 시크릿 모드를 걸러 주는 앱(v2, 앱 1.0.159~)이 보낸 것만 저장 (도연님 요청 2026-12-08)
  if (!(Number(body.v) >= 2)) return { ok: true, saved: 0, old: true };
  var c = getConfig_(), who = (body.who === c.partner || body.who === '남편' || body.who === 'partner') ? c.partner : c.me;
  var ss = ss_(), sh = ss.getSheetByName(SHEET_ACT);
  if (!sh) { sh = ss.insertSheet(SHEET_ACT); sh.getRange(1, 1, 1, 6).setValues([['일시', '누구', '앱', '행동', '내용', '그때 화면']]); sh.hideSheet(); }
  // 배터리·충전·스크린샷 같은 시스템 알림은 버림
  var NOISE_APP = /^(com\.android\.systemui|com\.samsung\.android\.app\.smartcapture|android|com\.android\.providers\..*|com\.samsung\.android\.lool|com\.sec\.android\.app\.launcher)$/;
  var rows = (body.appEvents || []).filter(function (e) { return !(e.a === '알림' && NOISE_APP.test(String(e.app))); }).slice(0, 500).map(function (e) {
    return [new Date(e.t), who, PKG_NAMES[e.app] || String(e.app), String(e.a || ''), String(e.x || '').slice(0, 200), String(e.s || '').slice(0, 800)];
  });
  if (rows.length) sh.getRange(sh.getLastRow() + 1, 1, rows.length, 6).setValues(rows);
  var extra = sh.getLastRow() - 1 - 30000; if (extra > 1000) sh.deleteRows(2, extra);
  var apps = JSON.parse(props_().getProperty('ACTIVITY_APPS') || '["*"]');
  return { ok: true, saved: rows.length, apps: apps };
}
function readActivity_(n) {
  var sh = ss_().getSheetByName(SHEET_ACT); if (!sh || sh.getLastRow() < 2) return [];
  var cnt = Math.min(n, sh.getLastRow() - 1);
  return sh.getRange(sh.getLastRow() - cnt + 1, 1, cnt, 6).getValues().map(function (r) {
    return { t: Utilities.formatDate(new Date(r[0]), 'Asia/Seoul', 'MM/dd HH:mm'), who: r[1], app: r[2], a: r[3], x: r[4], s: r[5] };
  });
}

/**
 * 비서 채팅이 쓰는 데이터 (본인 개인 키만): 폰 사용 요약, 앱 안 활동, 가계부 사용, 기억 메모
 * 기억 메모는 스크립트 속성 ASSIST_MEM 에 [{t, x}] 로 (최대 80개)
 */
function apiAssist(key, kind, arg) {
  var v = auth_(key);
  if (v.role !== 'me') throw new Error('본인만 쓸 수 있어요');
  var pp = props_();
  var mem = function () { try { return JSON.parse(pp.getProperty('ASSIST_MEM') || '[]'); } catch (e) { return []; } };
  switch (kind) {
    case 'phone': return phoneSummary_(Math.min(Number(arg) || 7, 60));
    case 'activity': return readActivity_(Math.min(Number(arg) || 80, 400));
    case 'usage': return usageSummary_(Math.min(Number(arg) || 14, 90));
    case 'memory': return mem();
    case 'msgs': return readAssistMsgs_(Math.min(Number(arg) || 60, 200));
    case 'pair_ok': {
      var pr = null; try { pr = JSON.parse(pp.getProperty('ASSIST_PAIR') || 'null'); } catch (e) {}
      if (!pr || pr.ok || Date.now() - pr.at > 7 * 864e5) throw new Error('연결 요청이 만료됐어요');
      pr.ok = true; pp.setProperty('ASSIST_PAIR', JSON.stringify(pr)); return true;
    }
    case 'file': {   // 비서에게 사진·파일 보내기: { name, mime, data(base64), text }
      var f = arg || {}, data = String(f.data || '');
      if (!data || data.length > 11500000) throw new Error('파일이 너무 커요 (8MB까지)');
      var id = saveAssistFile_(String(f.name || 'file').slice(0, 120), String(f.mime || 'application/octet-stream'), data);
      var meta = { type: 'file', id: id, name: String(f.name || 'file').slice(0, 120), mime: String(f.mime || ''), size: Math.round(data.length * 3 / 4), src: String(f.src || '') };
      assistSheet_().appendRow([new Date(), String(f.text || '').slice(0, 2000), '', 'u', JSON.stringify(meta)]);
      if (!f.quiet) pp.setProperty('ASSIST_PENDING', String(Date.now()));   // quiet: 여러 개를 올리는 중 (마지막 말과 함께 비서가 받음)
      return meta;
    }
    case 'fileget': return readAssistFile_(String(arg || ''));
    case 'last': return Number(pp.getProperty('ASSIST_LAST') || 0);
    case 'poll': {   // { since, hold } : 모찌의 새 말을 한 번에. hold초(최대 20) 동안 잡고 있다가 오면 바로 줌 (폰 조작 왕복 줄이기)
      var po = arg || {}, since = Number(po.since) || 0, end = Date.now() + Math.min(Number(po.hold) || 0, 20) * 1000, ca = CacheService.getScriptCache();
      var last = Number(pp.getProperty('ASSIST_LAST') || 0);
      while (last <= since && Date.now() < end) { Utilities.sleep(400); last = Math.max(last, Number(ca.get('ASSIST_LAST') || 0)); }
      return { last: last, msgs: since && last > since ? readAssistMsgs_(8) : [] };
    }
    case 'heard': return { at: Number(CacheService.getScriptCache().get('ASSIST_HEARD') || 0), url: pp.getProperty('ASSIST_SESSION') || '' };   // 모찌가 마지막으로 들은 때
    case 'routines': return routines_();
    case 'routine_on': {   // 주인이 루틴 켜기/끄기: { id, on }
      var rs = routines_(), r = rs.filter(function (x) { return x.id === String((arg || {}).id); })[0];
      if (!r) throw new Error('없는 루틴'); r.on = !!(arg || {}).on; pp.setProperty('ASSIST_ROUTINES', JSON.stringify(rs)); return rs;
    }
    case 'status': {   // 모찌가 지금 하는 일 (답 쓰는 동안 채팅창에 보임): { t, at } 또는 null
      var st = null; try { st = JSON.parse(pp.getProperty('ASSIST_STATUS') || 'null'); } catch (e) {}
      return st && Date.now() - st.at < 15 * 60000 ? st : null;
    }   // 비서가 마지막으로 말한 시각 (가볍게 확인용)
    case 'ask': {
      var text = String(arg || '').trim(); text = text.slice(0, /^\[폰 화면\]/.test(text) ? 12000 : 2000); if (!text) return false;
      var now = new Date(); assistSheet_().appendRow([now, text, '', 'u', '']);
      pp.setProperty('ASSIST_PENDING', String(Date.now())); CacheService.getScriptCache().put('ASSIST_ASKED', String(Date.now()), 600); pp.deleteProperty('ASSIST_STATUS'); return now.getTime();   // 서버 시각 (음성 대화가 이 뒤의 답을 기다림)
    }
    case 'box': return readBox_(String(arg || ''));
    case 'box_add': return addBox_(arg || {}, 'me');
    case 'box_file': {   // 보관함에 바로 파일 넣기 (대화에는 안 올림)
      var bf = arg || {}, bd = String(bf.data || '');
      if (!bd || bd.length > 11500000) throw new Error('파일이 너무 커요 (8MB까지)');
      var fid = saveAssistFile_(String(bf.name || 'file').slice(0, 120), String(bf.mime || 'application/octet-stream'), bd);
      return addBox_({ fileId: fid, title: bf.title, memo: bf.memo, tags: bf.tags }, 'me');
    }
    case 'box_del': return delBox_(String(arg || ''));
    case 'msgsearch': return searchAssistMsgs_(String(arg || ''));
    case 'calendar_put': pp.setProperty('ASSIST_CAL', JSON.stringify({ at: Date.now(), events: (arg || []).slice(0, 60) }).slice(0, 9000)); return true;
    case 'remember': {
      var m = mem(), x = String(arg || '').trim().slice(0, 300);
      if (x && !m.some(function (o) { return o.x === x; })) m.push({ t: Utilities.formatDate(new Date(), 'Asia/Seoul', 'yyyy-MM-dd'), x: x });
      while (JSON.stringify(m).length > 8000 && m.length) m.shift();
      pp.setProperty('ASSIST_MEM', JSON.stringify(m.slice(-80))); return m.length;
    }
    case 'forget': {
      var m2 = mem(), q = String(arg || '');
      var keep = m2.filter(function (o, i) { return String(i) !== q && o.x.indexOf(q) < 0; });
      pp.setProperty('ASSIST_MEM', JSON.stringify(keep)); return m2.length - keep.length;
    }
  }
  throw new Error('unknown kind');
}

/* ───────────── 비서 (구독 Claude 클라우드 세션) ─────────────
 * 정해진 시각에 Claude Code 클라우드 세션이 열려 assistant/ledger.mjs 로 이 API를 부름.
 * 세션 환경에 LEDGER_TOKEN(= 아래 토큰, 도연님 앱 설정에서 복사)을 넣어 둠 → 도연님 개인 보기 권한.
 */
var SHEET_ASSIST = '비서';
function assistToken_() {
  var pp = props_(), t = pp.getProperty('ASSIST_TOKEN');
  if (!t) { t = 'at_' + Utilities.getUuid().replace(/-/g, ''); pp.setProperty('ASSIST_TOKEN', t); }
  return t;
}
function assistSheet_() {
  var ss = ss_(), sh = ss.getSheetByName(SHEET_ASSIST);
  if (!sh) { sh = ss.insertSheet(SHEET_ASSIST); sh.getRange(1, 1, 1, 5).setValues([['일시', '내용', '링크', '누가', '할일']]); sh.hideSheet(); }
  return sh;
}
/** 대화: r = 'u'(도연님) | 'a'(비서), act = 폰이 할 일(일정 추가 등) */
function readAssistMsgs_(n) {
  var sh = ss_().getSheetByName(SHEET_ASSIST); if (!sh || sh.getLastRow() < 2) return [];
  var cnt = Math.min(n, sh.getLastRow() - 1);
  return sh.getRange(sh.getLastRow() - cnt + 1, 1, cnt, 5).getValues().map(function (r) {
    var act = null; try { act = r[4] ? JSON.parse(r[4]) : null; } catch (e) {}
    return { at: new Date(r[0]).getTime(), t: String(r[1]), link: String(r[2] || ''), r: r[3] === 'u' ? 'u' : 'a', act: act };
  });
}
/* 비서에게 보낸 사진·파일: 숨긴 시트 「비서파일」 (id, 일시, 이름, 종류, base64 조각...) — 드라이브 권한 없이 */
var SHEET_AFILE = '비서파일', AFILE_CHUNK = 45000;
function saveAssistFile_(name, mime, data) {
  var ss = ss_(), sh = ss.getSheetByName(SHEET_AFILE);
  if (!sh) { sh = ss.insertSheet(SHEET_AFILE); sh.hideSheet(); }
  var id = 'f' + Date.now().toString(36) + Math.random().toString(36).slice(2, 6), parts = [];
  for (var i = 0; i < data.length; i += AFILE_CHUNK) parts.push(data.slice(i, i + AFILE_CHUNK));
  if (sh.getMaxColumns() < 4 + parts.length) sh.insertColumnsAfter(sh.getMaxColumns(), 4 + parts.length - sh.getMaxColumns());
  var lock = LockService.getScriptLock(); lock.waitLock(20000);
  try { sh.getRange(sh.getLastRow() + 1, 1, 1, 4 + parts.length).setValues([[id, new Date(), name, mime].concat(parts)]); } finally { lock.releaseLock(); }
  // 오래된 것 정리: 60개 넘으면 앞에서부터 지움 (시트가 무거워지지 않게)
  if (sh.getLastRow() > 60) sh.deleteRows(1, sh.getLastRow() - 60);
  return id;
}
function readAssistFile_(id) {
  var f = null, sh = null;
  [SHEET_BOXF, SHEET_AFILE].some(function (n) {   // 보관한 것 먼저 (지워지지 않음), 없으면 최근 대화 첨부
    var x = ss_().getSheetByName(n); if (!x || !id || x.getLastRow() < 1) return false;
    var g = x.getRange(1, 1, x.getLastRow(), 1).createTextFinder(id).matchEntireCell(true).findNext();
    if (g) { f = g; sh = x; return true; } return false;
  });
  if (!f) return null;
  var r = f.getRow(), row = sh.getRange(r, 1, 1, sh.getLastColumn()).getValues()[0];
  return { id: id, name: String(row[2]), mime: String(row[3]), data: row.slice(4).join('') };
}
/* 비서 보관함: 도연님과 비서가 함께 쓰는 파일·링크·메모 저장소 (숨긴 시트 「비서보관함」, 파일 본문은 「비서보관파일」 — 자동으로 안 지움) */
var SHEET_BOX = '비서보관함', SHEET_BOXF = '비서보관파일';
function boxSheet_() {
  var ss = ss_(), sh = ss.getSheetByName(SHEET_BOX);
  if (!sh) { sh = ss.insertSheet(SHEET_BOX); sh.getRange(1, 1, 1, 9).setValues([['id', '일시', '종류', '제목', '링크', '파일', '메모', '태그', '누가']]); sh.hideSheet(); }
  return sh;
}
function readBox_(q) {
  var sh = ss_().getSheetByName(SHEET_BOX); if (!sh || sh.getLastRow() < 2) return [];
  q = q.toLowerCase();
  return sh.getRange(2, 1, sh.getLastRow() - 1, 9).getValues().map(function (r) {
    var f = null; try { f = r[5] ? JSON.parse(r[5]) : null; } catch (e) {}
    return { id: String(r[0]), at: new Date(r[1]).getTime(), kind: String(r[2]), title: String(r[3]), url: String(r[4] || ''), file: f, memo: String(r[6] || ''), tags: String(r[7] || ''), by: String(r[8] || '') };
  }).filter(function (x) { return !q || [x.title, x.url, x.memo, x.tags, x.file && x.file.name].join(' ').toLowerCase().indexOf(q) >= 0; }).reverse();
}
/** o: { title, url?, fileId?, memo?, tags?, text? } — fileId는 대화로 받은 첨부 id, 보관하면 지워지지 않는 곳으로 복사 */
function addBox_(o, by) {
  var title = String(o.title || '').trim().slice(0, 120), url = String(o.url || '').trim().slice(0, 1000), memo = String(o.memo || o.text || '').slice(0, 20000), f = null;
  if (o.fileId) {
    var src = readAssistFile_(String(o.fileId)); if (!src) throw new Error('파일을 못 찾았어요');
    var ss = ss_(), sh = ss.getSheetByName(SHEET_BOXF); if (!sh) { sh = ss.insertSheet(SHEET_BOXF); sh.hideSheet(); }
    var parts = []; for (var i = 0; i < src.data.length; i += AFILE_CHUNK) parts.push(src.data.slice(i, i + AFILE_CHUNK));
    if (sh.getMaxColumns() < 4 + parts.length) sh.insertColumnsAfter(sh.getMaxColumns(), 4 + parts.length - sh.getMaxColumns());
    sh.getRange(sh.getLastRow() + 1, 1, 1, 4 + parts.length).setValues([[src.id, new Date(), src.name, src.mime].concat(parts)]);
    f = { id: src.id, name: src.name, mime: src.mime, size: Math.round(src.data.length * 3 / 4) };
    if (!title) title = src.name;
  }
  if (!title) title = url ? url.replace(/^https?:\/\/(www\.)?/, '').slice(0, 60) : memo.split('\n')[0].slice(0, 40);
  if (!title) throw new Error('저장할 내용이 없어요');
  var id = 'b' + Date.now().toString(36), kind = f ? 'file' : url ? 'link' : 'note';
  boxSheet_().appendRow([id, new Date(), kind, title, url, f ? JSON.stringify(f) : '', memo, String(o.tags || '').slice(0, 200), by === 'ai' ? '비서' : '나']);
  return { id: id, kind: kind, title: title };
}
function delBox_(id) {
  var sh = ss_().getSheetByName(SHEET_BOX); if (!sh || !id || sh.getLastRow() < 2) return false;
  var f = sh.getRange(2, 1, sh.getLastRow() - 1, 1).createTextFinder(id).matchEntireCell(true).findNext(); if (!f) return false;
  var meta = null; try { meta = JSON.parse(sh.getRange(f.getRow(), 6).getValue() || 'null'); } catch (e) {}
  sh.deleteRow(f.getRow());
  var fs = meta && ss_().getSheetByName(SHEET_BOXF);
  if (fs && fs.getLastRow() > 0) { var g = fs.getRange(1, 1, fs.getLastRow(), 1).createTextFinder(meta.id).matchEntireCell(true).findNext(); if (g) fs.deleteRow(g.getRow()); }
  return true;
}
/** 지난 비서 대화 전체에서 찾기 */
function searchAssistMsgs_(q) {
  var sh = ss_().getSheetByName(SHEET_ASSIST); if (!sh || sh.getLastRow() < 2 || !q) return [];
  q = q.toLowerCase();
  return sh.getRange(2, 1, sh.getLastRow() - 1, 5).getValues().filter(function (r) { return (String(r[1]) + ' ' + String(r[4])).toLowerCase().indexOf(q) >= 0; })
    .slice(-40).map(function (r) { return { at: new Date(r[0]).getTime(), r: r[3] === 'u' ? 'u' : 'a', t: String(r[1]).slice(0, 600) }; });
}
/* 딸깍 연결: 비서 세션이 요청 → 도연님이 앱에서 「연결 허용」 → 세션이 토큰을 한 번 받아 감 */
function pairPending_() {
  try { var p = JSON.parse(props_().getProperty('ASSIST_PAIR') || 'null'); } catch (e) { return null; }
  return p && !p.ok && Date.now() - p.at < 7 * 864e5 ? { short: p.code.slice(-4).toUpperCase(), at: p.at } : null;
}
function assistPair_(b) {
  var pp = props_(), code = String(b.code || '');
  if (!/^[a-z0-9]{24,64}$/.test(code)) return { ok: false, error: 'bad code' };
  var p = null; try { p = JSON.parse(pp.getProperty('ASSIST_PAIR') || 'null'); } catch (e) {}
  if (b.pair === 'req') { pp.setProperty('ASSIST_PAIR', JSON.stringify({ code: code, at: Date.now(), ok: false })); bump_(); return { ok: true, short: code.slice(-4).toUpperCase() }; }
  if (b.pair === 'poll') {
    if (!p || p.code !== code || Date.now() - p.at > 7 * 864e5) return { ok: false, error: 'expired' };
    if (!p.ok) return { ok: true, waiting: true };
    pp.deleteProperty('ASSIST_PAIR');
    return { ok: true, token: assistToken_() };
  }
  return { ok: false, error: 'bad' };
}
/** 모찌 루틴 (정해진 때 알아서 하는 일): [{ id, when, title, what, on }] — 실제로 깨우는 건 비서 세션의 예약 작업 */
function routines_() { try { return JSON.parse(props_().getProperty('ASSIST_ROUTINES') || '[]'); } catch (e) { return []; } }
function putRoutine_(r) {
  r = r || {}; var id = String(r.id || '').trim(); if (!id) throw new Error('id가 필요해요');
  var rs = routines_(), cur = rs.filter(function (x) { return x.id === id; })[0];
  if (!cur) { cur = { id: id, on: true }; rs.push(cur); }
  ['when', 'title', 'what'].forEach(function (k) { if (r[k] != null) cur[k] = noDot_(String(r[k])).slice(0, 300); });
  if (r.on != null) cur.on = !!r.on;
  props_().setProperty('ASSIST_ROUTINES', JSON.stringify(rs.slice(0, 30))); return cur;
}

/** 주인이 가운뎃점(·)을 싫어함 (AI 티) → 모찌 말에서 없앰: 줄 앞은 「- 」, 나머지는 「, 」 */
function noDot_(t) { return String(t).replace(/^([ \t]*)·\s*/gm, '$1- ').replace(/\s*·\s*/g, ', '); }
function assistCmd_(b) {
  var tok = props_().getProperty('ASSIST_TOKEN');
  if (!tok || b.at !== tok) return { ok: false, error: 'bad token' };
  var k = getConfig_().meKey, a = b.args || [];
  try {
    switch (b.cmd) {
      case 'load': return { ok: true, result: apiLoad(k) };
      case 'phone': case 'activity': case 'usage': case 'memory': case 'remember': case 'forget': case 'msgs':
        return { ok: true, result: apiAssist(k, b.cmd, a[0]) };
      case 'box': return { ok: true, result: readBox_(String(a[0] || '')) };
      case 'keep': return { ok: true, result: addBox_(a[0] || {}, 'ai') };
      case 'unkeep': return { ok: true, result: delBox_(String(a[0] || '')) };
      case 'msgsearch': return { ok: true, result: searchAssistMsgs_(String(a[0] || '')) };
      case 'calendar': return { ok: true, result: JSON.parse(props_().getProperty('ASSIST_CAL') || 'null') };
      case 'file': return { ok: true, result: readAssistFile_(String(a[0] || '')) };
      case 'update': return { ok: true, result: apiUpdate(k, String(a[0]), a[1] || {}) };
      case 'add': return { ok: true, result: apiAdd(k, a[0] || {}) };
      case 'routines': return { ok: true, result: routines_() };
      case 'routine': return { ok: true, result: putRoutine_(a[0]) };
      case 'routine_del': { var rd = routines_().filter(function (x) { return x.id !== String(a[0]); }); props_().setProperty('ASSIST_ROUTINES', JSON.stringify(rd)); return { ok: true, result: rd.length }; }
      case 'sub': return { ok: true, result: editSub_(a[0], a[1] || {}) };
      case 'fixed': return { ok: true, result: JSON.parse(props_().getProperty('FIXED_MANUAL') || '[]') };
      case 'fixed_add': {   // 같은 이름이 있으면 고쳐 씀 (중복 없게)
        var fx = a[0] || {}, fl = JSON.parse(props_().getProperty('FIXED_MANUAL') || '[]');
        if (!fx.name || !(Number(fx.amount) > 0)) return { ok: false, error: 'name, amount 필요' };
        fl = fl.filter(function (f) { return f.name !== String(fx.name); }).concat([fx]);
        apiSetFixed(k, fl); return { ok: true, result: JSON.parse(props_().getProperty('FIXED_MANUAL')) };
      }
      case 'recurstop': {   // recurstop <이름 일부> [마지막 달 YYYYMM, 0이면 되돌리기] : 저절로 찾은 반복 항목을 그만 보이게
        var rq = String(a[0] || '').toLowerCase().replace(/\s/g, ''), rm = JSON.parse(props_().getProperty('RECUR_STOP') || '{}');
        if (!rq) return { ok: true, result: rm };
        var rt = ss_().getSheetByName(SHEET_TX), names = {};
        if (rt.getLastRow() > 1) rt.getRange(2, 1, rt.getLastRow() - 1, TX_HEADERS.length).getValues().forEach(function (r) {
          var mn = String(r[COL['가맹점']]); if (mn.toLowerCase().replace(/\s/g, '').indexOf(rq) >= 0) names[(r[COL['구분']] === '수입' ? 'in:' : 'out:') + (mn.replace(/[\s\d\-_.,()·]+$/g, '').replace(/\s+/g, '').slice(0, 12) || mn)] = 1;   // Index.html normKey와 같게
        });
        var keys = Object.keys(names);
        if (!keys.length) return { ok: false, error: '그런 거래가 없어요: ' + a[0] };
        if (keys.length > 1) return { ok: false, error: '여러 개예요: ' + keys.join(', ') + ' (더 길게 써 주세요)' };
        var ry = Number(a[1]); if (ry && !(ry > 202000 && ry % 100 >= 1 && ry % 100 <= 12)) return { ok: false, error: '달은 YYYYMM' };
        apiSetRecurStop(k, keys[0], ry || 0);
        return { ok: true, result: { key: keys[0], until: ry || 0 } };
      }
      case 'fixed_del': {
        var fl2 = JSON.parse(props_().getProperty('FIXED_MANUAL') || '[]'), n0 = fl2.length;
        fl2 = fl2.filter(function (f) { return f.name !== String(a[0]); });
        if (fl2.length === n0) return { ok: false, error: '그 이름 없음' };
        apiSetFixed(k, fl2); return { ok: true, result: fl2.length };
      }
      case 'raw': {   // 거래 한 줄의 원문 알림 글 (읽기만)
        var shR = ss_().getSheetByName(SHEET_TX), rr = findRow_(shR, String(a[0]));
        if (rr < 2) return { ok: false, error: '거래를 찾을 수 없음' };
        return { ok: true, result: String(shR.getRange(rr, COL['원문'] + 1).getValue() || '(원문 없음)') };
      }
      case 'undup': {   // 중복 하나 지우기: 남길 줄(a[1])과 금액, 날짜, 결제수단, 잔액이 똑같을 때만 (일반 삭제는 없음)
        var shU = ss_().getSheetByName(SHEET_TX), rd1 = shU.getRange(findRow_(shU, String(a[0])), 1, 1, TX_HEADERS.length).getValues()[0],
          rk1 = shU.getRange(findRow_(shU, String(a[1])), 1, 1, TX_HEADERS.length).getValues()[0];
        if (String(a[0]) === String(a[1])) return { ok: false, error: '같은 id' };
        var same = ['구분', '금액', '누구', '결제수단', '잔액'].every(function (h) { return String(rd1[COL[h]]) === String(rk1[COL[h]]); }) &&
          Math.abs(new Date(rd1[COL['일시']]) - new Date(rk1[COL['일시']])) <= 60000 && merchKey_(rd1[COL['가맹점']]) === merchKey_(rk1[COL['가맹점']]);
        // force (도연님 허용 2026-12-14): 도연님이 지우라고 한 비슷한 중복. 금액이 같고 3일 안일 때만
        var force = a[2] === 'force' && Number(rd1[COL['금액']]) === Number(rk1[COL['금액']]) &&
          Math.abs(new Date(rd1[COL['일시']]) - new Date(rk1[COL['일시']])) <= 3 * 86400000;
        if (!same && !force) return { ok: false, error: a[2] === 'force' ? '금액이 다르거나 3일 넘게 떨어져 있어서 안 지움' : '두 줄이 똑같지 않아서 안 지움 (도연님이 지우라고 했으면 --force)' };
        apiDelete(k, String(a[0]));
        appendLog_([new Date(), '비서', force && !same ? '중복 지움(force)' : '중복 지움', JSON.stringify(rd1.map(String)).slice(0, 1500), '지움 ' + a[0] + ' (남김 ' + a[1] + ')', '']); flushLog_();
        return { ok: true, result: a[0] };
      }
      case 'say': {
        assistSheet_().appendRow([new Date(), noDot_(String(a[0] || '')).slice(0, 4000), String(a[1] || ''), 'a', a[2] ? JSON.stringify(a[2]).slice(0, 30000) : '']);
        var pp = props_(); var lt = String(Date.now()); pp.setProperty('ASSIST_LAST', lt); CacheService.getScriptCache().put('ASSIST_LAST', lt, 600); pp.deleteProperty('ASSIST_PENDING'); pp.deleteProperty('ASSIST_STATUS');
        return { ok: true };
      }
      case 'status': {   // 모찌가 지금 하는 일 알리기 (빈 글이면 지움)
        var stt = noDot_(String(a[0] || '')).trim().slice(0, 80);
        if (stt) props_().setProperty('ASSIST_STATUS', JSON.stringify({ t: stt, at: Date.now() })); else props_().deleteProperty('ASSIST_STATUS');
        return { ok: true };
      }
      case 'hello': props_().setProperty('ASSIST_SESSION', /^https:\/\/claude\.ai\/code\/session_\w+$/.test(a[0]) ? a[0] : ''); return { ok: true };   // 「깨우기」 단추가 열 곳
      case 'inbox': {   // 아직 답 안 한 도연님 말 (빠른 확인: 기다리는 말이 없으면 시트를 안 읽음)
        CacheService.getScriptCache().put('ASSIST_HEARD', String(Date.now()), 21600);   // 모찌가 듣고 있다는 표시
        // inbox <since> <hold초>: 폰 결과가 올 때까지 잡고 있다가 바로 줌 (최대 20초)
        if (a[1]) { var ce = Date.now() + Math.min(Number(a[1]) || 0, 20) * 1000, cq = CacheService.getScriptCache();
          while (Number(cq.get('ASSIST_ASKED') || 0) <= (Number(a[0]) || 0) && Date.now() < ce) Utilities.sleep(400); }
        if (!props_().getProperty('ASSIST_PENDING')) return { ok: true, result: [] };
        var all = readAssistMsgs_(30), out = [];
        for (var i = all.length - 1; i >= 0 && all[i].r === 'u'; i--) out.unshift(all[i]);
        return { ok: true, result: out };
      }
    }
    return { ok: false, error: 'unknown cmd' };
  } catch (err) { return { ok: false, error: String(err && err.message || err) }; }
}

/** 최근 N일 요약: 앱별 하루 평균 사용분·연 횟수, 자주 여는 시간대 */
function phoneSummary_(days) {
  var sh = ss_().getSheetByName(SHEET_PHONE); if (!sh || sh.getLastRow() < 2) return { days: 0, apps: [] };
  var since = Utilities.formatDate(new Date(Date.now() - days * 86400000), 'Asia/Seoul', 'yyyy-MM-dd');
  var by = {}, dates = {};
  sh.getRange(2, 1, sh.getLastRow() - 1, 7).getValues().forEach(function (r) {
    var d = r[0] instanceof Date ? Utilities.formatDate(r[0], 'Asia/Seoul', 'yyyy-MM-dd') : String(r[0]);
    if (d < since) return; dates[d] = 1;
    var b = by[r[2]] = by[r[2]] || { app: r[3] === r[2] ? (PKG_NAMES[r[2]] || r[3]) : r[3], min: 0, opens: 0, hours: [] };
    b.min += Number(r[4]) || 0; b.opens += Number(r[5]) || 0;
    try { JSON.parse(r[6] || '[]').forEach(function (v, h) { b.hours[h] = (b.hours[h] || 0) + v; }); } catch (e) {}
  });
  var n = Object.keys(dates).length || 1;
  var apps = Object.keys(by).map(function (k) {
    var b = by[k], peak = b.hours.map(function (v, h) { return [h, v || 0]; }).sort(function (x, y) { return y[1] - x[1]; }).slice(0, 3).filter(function (x) { return x[1]; }).map(function (x) { return x[0] + '시'; });
    return { app: b.app, pkg: k, minPerDay: Math.round(b.min / n), opensPerDay: Math.round(b.opens / n * 10) / 10, peak: peak };
  }).sort(function (x, y) { return y.minPerDay - x.minPerDay || y.opensPerDay - x.opensPerDay; });
  return { days: n, apps: apps.slice(0, 40) };
}

/* ───────────── 앱 사용 기록 (어떤 화면·기능을 자주 쓰는지 → 위젯·비서 기능 고르는 데 씀) ───────────── */
var SHEET_USAGE = '사용기록';
function apiUsage(key, events) {
  var v = auth_(key);
  if (!events || !events.length) return true;
  var ss = ss_(), sh = ss.getSheetByName(SHEET_USAGE);
  if (!sh) { sh = ss.insertSheet(SHEET_USAGE); sh.getRange(1, 1, 1, 4).setValues([['일시', '누구', '행동', '내용']]); sh.hideSheet(); }
  var who = v.role === 'shared' ? '공용' : v.name;
  var rows = events.slice(0, 50).map(function (e) { return [new Date(e.t || Date.now()), who, String(e.a || '').slice(0, 40), String(e.d || '').slice(0, 80)]; });
  sh.getRange(sh.getLastRow() + 1, 1, rows.length, 4).setValues(rows);
  var extra = sh.getLastRow() - 1 - 20000; if (extra > 1000) sh.deleteRows(2, extra);
  return true;
}
/** 최근 N일 사용 요약 (행동별·내용별 횟수) */
function usageSummary_(days) {
  var sh = ss_().getSheetByName(SHEET_USAGE); if (!sh || sh.getLastRow() < 2) return {};
  var since = Date.now() - days * 86400000, out = {};
  sh.getRange(2, 1, sh.getLastRow() - 1, 4).getValues().forEach(function (r) {
    if (new Date(r[0]).getTime() < since) return;
    var k = r[1] + ' | ' + r[2] + (r[3] ? ' | ' + r[3] : '');
    out[k] = (out[k] || 0) + 1;
  });
  return out;
}

function learnRule_(keyword, category) {
  var sh = ss_().getSheetByName(SHEET_RULES);
  var n = sh.getLastRow();
  if (n > 1) {
    var vals = sh.getRange(2, 1, n - 1, 1).getValues();
    for (var i = 0; i < vals.length; i++) {
      if (vals[i][0] === keyword) { sh.getRange(i + 2, 2, 1, 2).setValues([[category, new Date()]]); return; }
    }
  }
  sh.appendRow([keyword, category, new Date()]);
}

function apiAdd(key, t) {
  auth_(key);
  return addTransaction_({
    type: t.type || '지출', amount: Number(t.amount), date: t.date ? new Date(t.date) : new Date(),
    merchant: t.merchant || '(직접입력)', category: t.category, who: t.who, memo: t.memo, account: t.account || '현금', raw: ''
  }, { source: '직접입력', sourceId: '' });
}

function apiDelete(key, id) {
  var v = auth_(key);
  var lock = LockService.getScriptLock(); lock.waitLock(20000);
  try {
    var sh = ss_().getSheetByName(SHEET_TX);
    var row = findRow_(sh, id);
    assertCanSee_(v, sh, row, getConfig_());
    sh.deleteRow(row); bump_();
    return true;
  } finally { lock.releaseLock(); }
}

/** 예산(카테고리) 또는 카드 실적 목표("카드:이름") 저장 */
function apiSetBudget(key, category, amount) {
  auth_(key);
  var sh = ss_().getSheetByName(SHEET_BUDGET);
  var n = sh.getLastRow();
  var vals = n > 1 ? sh.getRange(2, 1, n - 1, 1).getValues() : [];
  for (var i = 0; i < vals.length; i++) {
    if (vals[i][0] === category) { sh.getRange(i + 2, 2).setValue(Number(amount) || 0); bump_(); return true; }
  }
  sh.appendRow([category, Number(amount) || 0]); bump_();
  return true;
}

/** 설정: 우리 가족 이름(통장 간 이동 인식용), 두 사람 이름 */
function apiSetSettings(key, s) {
  auth_(key);
  var p = props_();
  if (s.ownNames != null) p.setProperty('OWN_NAMES', String(s.ownNames));
  if (s.cycleStart) p.setProperty('CYCLE_START', String(Math.min(28, Math.max(1, Number(s.cycleStart)))));
  if (s.savingsGoal != null) p.setProperty('SAVINGS_GOAL', String(Number(s.savingsGoal) || 0));
  if (s.excludedAccounts != null) p.setProperty('EXCLUDED_ACCOUNTS', [].concat(s.excludedAccounts).join('|'));
  if (s.me) p.setProperty('ME_NAME', String(s.me));
  if (s.partner) p.setProperty('PARTNER_NAME', String(s.partner));
  relinkAll_();
  bump_();
  return true;
}

/** 신용카드 결제일 저장 */
function apiSetCard(key, name, payDay, from) {
  auth_(key);
  var m = JSON.parse(props_().getProperty('CARDS') || '{}');
  // from: 카드값이 빠져나가는 통장 이름 (없으면 기존 값 유지)
  if (Number(payDay) > 0) m[name] = { payDay: Math.min(31, Number(payDay)), from: from != null ? String(from) : ((m[name] || {}).from || '') }; else delete m[name];
  props_().setProperty('CARDS', JSON.stringify(m)); bump_();
  return true;
}

/** 직접 등록한 고정지출 저장 (전체 목록을 받음) */
/** 반복 지출 「이번 달까지만」: ym(마지막 달)을 넣으면 그 뒤 달부터 예정에서 빠짐. ym 비우면 되돌림 */
function apiSetRecurStop(key, rkey, ym) {
  auth_(key);
  var m = JSON.parse(props_().getProperty('RECUR_STOP') || '{}');
  if (Number(ym) > 0) m[String(rkey)] = Number(ym); else delete m[String(rkey)];
  props_().setProperty('RECUR_STOP', JSON.stringify(m)); bump_();
  return true;
}

function apiSetFixed(key, list) {
  auth_(key);
  var cF = getConfig_();
  var clean = (list || []).filter(function (f) { return f && f.name && Number(f.amount) > 0; }).map(function (f) {
    return { name: String(f.name).slice(0, 30), amount: Number(f.amount), day: Math.min(31, Math.max(1, Number(f.day) || 1)),
      account: String(f.account || ''), category: String(f.category || '주거/공과금'), match: String(f.match || ''), who: /^(남편|partner|배우자)$/.test(String(f.who || '')) ? cF.partner : /^(나|me)$/.test(String(f.who || '')) ? cF.me : String(f.who || '') };
  });
  props_().setProperty('FIXED_MANUAL', JSON.stringify(clean));
  bump_();
  return true;
}

/** 통장 잔액 직접 맞추기 (문자로 잔액이 안 오는 통장용) */
function apiSetBalance(key, name, amount) {
  var v = auth_(key);
  var c = getConfig_();
  var acct = c.accounts.filter(function (a) { return a.name === name; })[0];
  if (!acct || (acct.owner && acct.owner !== v.name)) throw new Error('통장을 찾을 수 없음');
  var b = JSON.parse(props_().getProperty('BALANCES') || '{}');
  b[name] = { amount: Number(amount) || 0, at: new Date().toISOString() };
  props_().setProperty('BALANCES', JSON.stringify(b));
  bump_();
  return true;
}

/** 대시보드의 '지금 메일 확인' 버튼 */
function apiScanNow(key) {
  auth_(key);
  return scanGmail();
}

/* ───────────── 월간 리포트 메일 ───────────── */

/** 한 달(달력 기준) 합계: 수입, 지출, 저축, 카테고리별, 사람별 */
function monthSums_(data, start, end) {
  var r = { byCat: {}, spend: 0, income: 0, saving: 0, byWho: {} };
  data.txs.forEach(function (t) {
    var d = new Date(t.date);
    if (d < start || d >= end || EXCLUDED_CATS[t.category]) return;
    var ex = data.excludedAccounts ? data.excludedAccounts.indexOf(t.account) >= 0 : /법인/.test(t.account);
    if (ex) return;
    if (t.type === '수입') { r.income += t.amount; return; }
    var v = t.type === '취소' ? -t.amount : t.amount;
    if (t.category === '저축/투자') { r.saving += v; return; }
    r.spend += v; r.byCat[t.category] = (r.byCat[t.category] || 0) + v; r.byWho[t.who] = (r.byWho[t.who] || 0) + v;
  });
  return r;
}

function monthlyReport() {
  var c = getConfig_();
  var data = apiLoad(c.viewKey);
  var now = new Date();
  var start = new Date(now.getFullYear(), now.getMonth() - 1, 1), end = new Date(now.getFullYear(), now.getMonth(), 1);
  var m = monthSums_(data, start, end), p = monthSums_(data, new Date(now.getFullYear(), now.getMonth() - 2, 1), start);
  var byCat = m.byCat, spend = m.spend, income = m.income, saving = m.saving, byWho = m.byWho;
  var fmt = function (n) { return Math.round(n).toLocaleString('ko-KR') + '원'; };
  var lines = Object.keys(byCat).sort(function (a, b) { return byCat[b] - byCat[a]; })
    .map(function (k) { return '- ' + k + ': ' + fmt(byCat[k]); });
  var ym = start.getFullYear() + '년 ' + (start.getMonth() + 1) + '월';
  var body = ym + ' 가계부 요약\n\n수입: ' + fmt(income) + '\n지출: ' + fmt(spend) + '\n저축: ' + fmt(saving) + '\n남은 돈: ' + fmt(income - spend - saving) +
    '\n\n사람별\n' + Object.keys(byWho).map(function (k) { return '- ' + k + ': ' + fmt(byWho[k]); }).join('\n') +
    '\n\n카테고리별\n' + lines.join('\n') + '\n\n대시보드: ' + ScriptApp.getService().getUrl() + '?k=' + c.viewKey;
  var to = [c.myEmail, c.partnerEmail].filter(Boolean).join(',');
  if (to) MailApp.sendEmail(to, '[우리집 가계부] ' + ym + ' 결산', body);
  // 모찌 대화창에도 결산 (지난달과 비교, 많이 늘어난 것)
  try {
    if (props_().getProperty('ASSIST_TOKEN')) {
      var diff = Object.keys(byCat).map(function (k) { return [k, byCat[k] - (p.byCat[k] || 0)]; }).filter(function (x) { return x[1] >= 30000; })
        .sort(function (a, b) { return b[1] - a[1]; }).slice(0, 3);
      var dsp = spend - p.spend;
      var txt = '📊 ' + (start.getMonth() + 1) + '월 결산\n' +
        '- 지출 ' + fmt(spend) + (p.spend ? ' (지난달보다 ' + fmt(Math.abs(dsp)) + (dsp >= 0 ? ' 더 씀)' : ' 덜 씀)') : '') + '\n' +
        '- 수입 ' + fmt(income) + ', 저축 ' + fmt(saving) + ', 남은 돈 ' + fmt(income - spend - saving) + '\n' +
        '- 많이 쓴 곳: ' + Object.keys(byCat).sort(function (a, b) { return byCat[b] - byCat[a]; }).slice(0, 3).map(function (k) { return k + ' ' + fmt(byCat[k]); }).join(', ') +
        (diff.length ? '\n- 지난달보다 늘어난 것: ' + diff.map(function (x) { return x[0] + ' +' + fmt(x[1]); }).join(', ') : '');
      assistSheet_().appendRow([new Date(), txt, '', 'a', '']);
      props_().setProperty('ASSIST_LAST', String(Date.now()));
    }
  } catch (e1) { console.error(e1); }
  // 매달 시트 사본을 드라이브에 백업 (사본은 공유되지 않음)
  try { ss_().copy('우리집 가계부 백업 ' + Utilities.formatDate(start, 'Asia/Seoul', 'yyyy-MM')); } catch (e2) { console.error(e2); }
}

/** 엑셀(CSV) 내보내기: 그 사람이 앱에서 볼 수 있는 거래만 */
function exportCsv_(k) {
  var d = apiLoad(k);
  var q = function (v) { v = String(v == null ? '' : v); return /[",\n]/.test(v) ? '"' + v.replace(/"/g, '""') + '"' : v; };
  var rows = [['일시', '구분', '금액', '가게', '카테고리', '누구', '결제수단', '메모']].concat(d.txs.slice().sort(function (a, b) { return new Date(b.date) - new Date(a.date); }).map(function (t) {
    return [Utilities.formatDate(new Date(t.date), 'Asia/Seoul', 'yyyy-MM-dd HH:mm'), t.type, t.amount, t.merchant, t.category, t.who, t.account, t.memo];
  }));
  return '\uFEFF' + rows.map(function (r) { return r.map(q).join(','); }).join('\r\n');
}

/* ───────────── 앱 업데이트 (도연님 허용 2026-12-08): 새 APK를 숨김 시트에 두고, 앱이 알림 → 도연님이 설치 확인 ───────────── */
var SHEET_APK = '앱업데이트', APK_CELL = 45000;
/** 새 앱 올리기: { t, ver, name, note, i, n, data(base64 조각) }. 토큰은 clasp 프로젝트의 Upload.gs에만 있음 */
function apkUpload_(u) {
  if (typeof APK_UP_TOKEN === 'undefined' || !u || u.t !== APK_UP_TOKEN) return { ok: false, error: 'bad key' };
  var ss = ss_(), sh = ss.getSheetByName(SHEET_APK);
  if (!sh) { sh = ss.insertSheet(SHEET_APK); sh.hideSheet(); }
  var i = Number(u.i), n = Number(u.n), data = String(u.data || ''), cells = [];
  if (i === 0) { sh.clear(); props_().deleteProperty('APK_VER'); }
  for (var p = 0; p < data.length; p += APK_CELL) cells.push(data.slice(p, p + APK_CELL));
  if (sh.getMaxColumns() < cells.length + 1) sh.insertColumnsAfter(sh.getMaxColumns(), cells.length + 1 - sh.getMaxColumns());
  sh.getRange(i + 1, 1, 1, cells.length + 1).setValues([[String(u.ver)].concat(cells)]);
  if (i === n - 1) props_().setProperty('APK_VER', JSON.stringify({ ver: Number(u.ver), name: String(u.name || ''), n: n, size: Number(u.size || 0), sha: String(u.sha || ''), note: String(u.note || '').slice(0, 300), at: Date.now() }));
  return { ok: true, i: i };
}
/** 앱: 서버에 있는 최신 버전 { ver, name, n, size, sha, note } (없으면 null) */
function apiAppVer() { var v = props_().getProperty('APK_VER'); return v ? JSON.parse(v) : null; }
/** 앱: i번째 조각(base64) */
function apiAppPart(k, i) {
  var sh = ss_().getSheetByName(SHEET_APK); if (!sh) return '';
  return sh.getRange(Number(i) + 1, 2, 1, Math.max(1, sh.getLastColumn() - 1)).getValues()[0].join('');
}
