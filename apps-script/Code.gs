/**
 * 우리집 자동 가계부 — Google Apps Script 서버
 *
 * 들어오는 경로
 *  1) Gmail: 5분마다 카드/은행/쇼핑 메일을 읽어 자동 등록 (scanGmail)
 *  2) 핸드폰: 카드·은행 문자/알림을 단축어(iPhone)·MacroDroid(Android)가 웹훅으로 전송 (doPost)
 *  3) 대시보드에서 수동 입력
 * 두 사람이 같은 대시보드 링크를 열면 10초 간격으로 변경 사항이 동기화됩니다.
 */

var SHEET_TX = '거래';
var SHEET_RULES = '분류규칙';
var SHEET_BUDGET = '예산';
var TX_HEADERS = ['ID', '일시', '구분', '금액', '가맹점', '카테고리', '누구', '결제수단', '출처', '메모', '원문', '소스ID', '등록시각'];
var COL = {}; TX_HEADERS.forEach(function (h, i) { COL[h] = i; });

var GMAIL_QUERY = '(승인 OR 결제 OR 입금 OR 출금 OR 영수증 OR 주문 OR 이용내역 OR 취소 OR 이체) -in:spam -in:trash';
var DUP_WINDOW_MS = 10 * 60 * 1000;

/* ───────────── 설정 ───────────── */

function props_() { return PropertiesService.getScriptProperties(); }

function getConfig_() {
  var p = props_().getProperties();
  return {
    viewKey: p.VIEW_KEY, hookKey: p.WEBHOOK_KEY,
    me: p.ME_NAME || '나', partner: p.PARTNER_NAME || '남편',
    myEmail: p.MY_EMAIL || Session.getEffectiveUser().getEmail(),
    partnerEmail: p.PARTNER_EMAIL || '',
    ssId: p.SPREADSHEET_ID
  };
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
 * 실행 후 [실행 로그]에 웹훅 키와 대시보드 키가 표시됩니다.
 */
function setup() {
  var p = props_();
  var ss = null;
  if (p.getProperty('SPREADSHEET_ID')) { try { ss = SpreadsheetApp.openById(p.getProperty('SPREADSHEET_ID')); } catch (e) {} }
  if (!ss) { try { ss = SpreadsheetApp.getActiveSpreadsheet(); } catch (e) {} }
  if (!ss) {   // 독립 스크립트로 설치된 경우 자동 생성
    try { ss = SpreadsheetApp.create('우리집 가계부'); }
    catch (e) {
      throw new Error('스프레드시트를 만들 수 없어요. Google 저장공간(드라이브·Gmail·포토 합계)이 꽉 찼는지 확인하세요: ' +
        'https://one.google.com/storage  (원래 오류: ' + e.message + ')');
    }
  }
  p.setProperty('SPREADSHEET_ID', ss.getId());
  if (!p.getProperty('VIEW_KEY')) p.setProperty('VIEW_KEY', randomKey_());
  if (!p.getProperty('WEBHOOK_KEY')) p.setProperty('WEBHOOK_KEY', randomKey_());
  if (!p.getProperty('LAST_GMAIL_SCAN')) p.setProperty('LAST_GMAIL_SCAN', String(Math.floor(Date.now() / 1000) - 3 * 86400));
  if (!p.getProperty('ME_NAME')) p.setProperty('ME_NAME', '나');
  if (!p.getProperty('PARTNER_NAME')) p.setProperty('PARTNER_NAME', '남편');

  ensureSheet_(ss, SHEET_TX, TX_HEADERS);
  ensureSheet_(ss, SHEET_RULES, ['키워드', '카테고리', '학습일']);
  var budget = ensureSheet_(ss, SHEET_BUDGET, ['카테고리', '월예산']);
  if (budget.getLastRow() < 2) {
    budget.getRange(2, 1, 6, 2).setValues([['전체', 2500000], ['식비', 600000], ['카페/간식', 100000],
      ['장보기', 400000], ['온라인쇼핑', 300000], ['교통', 150000]]);
  }

  ScriptApp.getProjectTriggers().forEach(function (t) { ScriptApp.deleteTrigger(t); });
  ScriptApp.newTrigger('scanGmail').timeBased().everyMinutes(5).create();
  ScriptApp.newTrigger('monthlyReport').timeBased().onMonthDay(1).atHour(9).create();

  scanGmail();
  var c = getConfig_();
  Logger.log('✅ 설정 완료\n대시보드 키: %s\n웹훅 키: %s\n이제 [배포 → 새 배포 → 웹 앱]을 진행하세요.', c.viewKey, c.hookKey);
}

/** 이름·이메일 변경용: 아래 값을 고쳐서 실행 */
function setPeople() {
  props_().setProperties({
    ME_NAME: '나',
    PARTNER_NAME: '남편',
    PARTNER_EMAIL: ''   // 남편 Gmail 주소 (월간 리포트 수신 + 전달 메일 구분용)
  });
}

function ensureSheet_(ss, name, headers) {
  var sh = ss.getSheetByName(name) || ss.insertSheet(name);
  if (sh.getLastRow() === 0) {
    sh.getRange(1, 1, 1, headers.length).setValues([headers]).setFontWeight('bold');
    sh.setFrozenRows(1);
  }
  return sh;
}

/* ───────────── 진입점 ───────────── */

function doGet(e) {
  // 최초 설치: ?setup=설치토큰 으로 열면 시트·키·트리거를 자동으로 만들고 연결 정보를 보여줍니다.
  if (e && e.parameter && e.parameter.setup && typeof SETUP_TOKEN !== 'undefined' && e.parameter.setup === SETUP_TOKEN) {
    if (!props_().getProperty('VIEW_KEY') || !props_().getProperty('SPREADSHEET_ID')) setup();
    return setupPage_();
  }
  var c = getConfig_();
  if (!e || !e.parameter || e.parameter.k !== c.viewKey) {
    return HtmlService.createHtmlOutput('<p style="font-family:sans-serif;padding:24px">링크가 올바르지 않습니다. 가계부 주소 전체(…?k=키)를 사용하세요.</p>');
  }
  var t = HtmlService.createTemplateFromFile('Index');
  t.viewKey = c.viewKey;
  return t.evaluate()
    .setTitle('우리집 가계부')
    .addMetaTag('viewport', 'width=device-width, initial-scale=1, viewport-fit=cover')
    .setXFrameOptionsMode(HtmlService.XFrameOptionsMode.ALLOWALL);
}

function setupPage_() {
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
    row('📊 가계부 화면 주소 (홈 화면에 추가 · 남편에게 공유)', dash, '이 주소는 두 사람만 알고 있어야 해요.') +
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
 *  - text: 문자/알림 원문 (여러 건이면 texts 배열)
 *  - who : '나' 또는 '남편' (설정한 이름)
 */
function doPost(e) {
  var body = {};
  try { body = JSON.parse(e.postData.contents); } catch (err) { body = e.parameter || {}; }
  var key = body.key || (e.parameter && e.parameter.key);
  if (key !== getConfig_().hookKey) return json_({ ok: false, error: 'bad key' });

  var texts = body.texts || [body.text];
  var results = texts.filter(Boolean).map(function (text) {
    var parsed = parseMessage(text);
    if (!parsed) return { ok: false, reason: '거래 문자가 아님' };
    return addTransaction_(parsed, {
      who: body.who, source: body.source || '핸드폰',
      sourceId: 'm:' + Utilities.base64EncodeWebSafe(Utilities.computeDigest(Utilities.DigestAlgorithm.MD5, String(text) + (body.who || '')))
    });
  });
  return json_({ ok: true, results: results });
}

function json_(o) {
  return ContentService.createTextOutput(JSON.stringify(o)).setMimeType(ContentService.MimeType.JSON);
}

/* ───────────── Gmail 자동 수집 ───────────── */

function scanGmail() {
  var p = props_();
  var c = getConfig_();
  var last = Number(p.getProperty('LAST_GMAIL_SCAN') || 0);
  var started = Math.floor(Date.now() / 1000);
  var threads = GmailApp.search(GMAIL_QUERY + ' after:' + last, 0, 100);
  var added = 0;
  threads.forEach(function (th) {
    th.getMessages().forEach(function (msg) {
      if (msg.getDate().getTime() / 1000 < last) return;
      var from = msg.getFrom();
      var fromName = from.replace(/<.*>/, '').replace(/"/g, '').trim();
      var parsed = parseEmail(msg.getSubject(), msg.getPlainBody(), fromName);
      if (!parsed) return;
      // 남편 메일: 남편 Gmail에서 "내주소+partner@gmail.com"으로 자동전달 하거나, 남편 주소에서 온 전달 메일
      var to = (msg.getTo() + ',' + msg.getCc()).toLowerCase();
      var isPartner = /\+(partner|husband|nampyeon)@/.test(to) ||
        (c.partnerEmail && from.toLowerCase().indexOf(c.partnerEmail.toLowerCase()) >= 0);
      var r = addTransaction_(parsed, { who: isPartner ? c.partner : c.me, source: '메일', sourceId: 'g:' + msg.getId() });
      if (r.ok) added++;
    });
  });
  p.setProperty('LAST_GMAIL_SCAN', String(started - 60));
  return added;
}

/* ───────────── 거래 저장 (중복제거·취소처리·자동분류) ───────────── */

function addTransaction_(t, meta) {
  var lock = LockService.getScriptLock();
  lock.waitLock(20000);
  try {
    var c = getConfig_();
    var sh = ss_().getSheetByName(SHEET_TX);
    var rows = sh.getLastRow() > 1 ? sh.getRange(2, 1, sh.getLastRow() - 1, TX_HEADERS.length).getValues() : [];
    var when = t.date instanceof Date ? t.date : new Date(t.date);
    var who = t.who || (meta.who === c.partner || meta.who === 'partner' || meta.who === '남편' ? c.partner : c.me);

    for (var i = rows.length - 1; i >= 0 && i >= rows.length - 300; i--) {
      var r = rows[i];
      if (meta.sourceId && r[COL['소스ID']] === meta.sourceId) return { ok: false, reason: '이미 등록됨' };
      // 같은 결제가 문자+알림+메일로 여러 번 오는 경우 (직접입력은 제외)
      if (meta.source !== '직접입력' && r[COL['출처']] !== '직접입력' &&
          Number(r[COL['금액']]) === t.amount && r[COL['구분']] === t.type && r[COL['누구']] === who &&
          Math.abs(new Date(r[COL['일시']]).getTime() - when.getTime()) <= DUP_WINDOW_MS &&
          (r[COL['출처']] !== meta.source || String(r[COL['가맹점']]).slice(0, 2) === String(t.merchant).slice(0, 2))) {
        return { ok: false, reason: '중복(다른 경로로 이미 등록)' };
      }
    }

    var category;
    if (t.type === '취소') {
      // 원거래를 찾아 같은 카테고리로 (금액·가맹점 일치, 최근 90일)
      for (var j = rows.length - 1; j >= 0; j--) {
        var o = rows[j];
        if (o[COL['구분']] === '지출' && o[COL['금액']] === t.amount &&
            String(o[COL['가맹점']]).slice(0, 3) === String(t.merchant).slice(0, 3)) { category = o[COL['카테고리']]; break; }
      }
    }
    category = t.category || category || categorize(t.merchant, t.type, getRules_());

    var row = [];
    row[COL['ID']] = Utilities.getUuid().slice(0, 8);
    row[COL['일시']] = when;
    row[COL['구분']] = t.type;
    row[COL['금액']] = t.amount;
    row[COL['가맹점']] = t.merchant;
    row[COL['카테고리']] = category;
    row[COL['누구']] = who;
    row[COL['결제수단']] = t.account || '';
    row[COL['출처']] = meta.source;
    row[COL['메모']] = t.memo || '';
    row[COL['원문']] = String(t.raw || '').slice(0, 500);
    row[COL['소스ID']] = meta.sourceId || '';
    row[COL['등록시각']] = new Date();
    sh.appendRow(row);
    bump_();
    return { ok: true, id: row[COL['ID']], type: t.type, amount: t.amount, merchant: t.merchant, category: category };
  } finally {
    lock.releaseLock();
  }
}

function getRules_() {
  var sh = ss_().getSheetByName(SHEET_RULES);
  if (!sh || sh.getLastRow() < 2) return [];
  return sh.getRange(2, 1, sh.getLastRow() - 1, 2).getValues().filter(function (r) { return r[0] && r[1]; });
}

function bump_() { props_().setProperty('VERSION', String(Date.now())); }

/* ───────────── 대시보드 API (google.script.run) ───────────── */

function auth_(key) {
  if (key !== getConfig_().viewKey) throw new Error('권한 없음');
}

function apiVersion(key) {
  auth_(key);
  return props_().getProperty('VERSION') || '0';
}

/** 최근 13개월 거래 + 예산 + 설정 */
function apiLoad(key) {
  auth_(key);
  var c = getConfig_();
  var ss = ss_();
  var sh = ss.getSheetByName(SHEET_TX);
  var since = new Date(); since.setMonth(since.getMonth() - 13); since.setDate(1);
  var rows = sh.getLastRow() > 1 ? sh.getRange(2, 1, sh.getLastRow() - 1, TX_HEADERS.length).getValues() : [];
  var txs = rows.filter(function (r) { return r[COL['ID']] && new Date(r[COL['일시']]) >= since; }).map(function (r) {
    return {
      id: r[COL['ID']], date: new Date(r[COL['일시']]).toISOString(), type: r[COL['구분']], amount: Number(r[COL['금액']]) || 0,
      merchant: String(r[COL['가맹점']]), category: String(r[COL['카테고리']]), who: String(r[COL['누구']]),
      account: String(r[COL['결제수단']]), source: String(r[COL['출처']]), memo: String(r[COL['메모']])
    };
  });
  var bsh = ss.getSheetByName(SHEET_BUDGET);
  var budgets = {};
  if (bsh && bsh.getLastRow() > 1) bsh.getRange(2, 1, bsh.getLastRow() - 1, 2).getValues().forEach(function (r) { if (r[0]) budgets[r[0]] = Number(r[1]) || 0; });
  return {
    txs: txs, budgets: budgets, me: c.me, partner: c.partner,
    categories: Object.keys(DEFAULT_CATEGORY_RULES).concat(['미분류']),
    version: props_().getProperty('VERSION') || '0',
    lastScan: Number(props_().getProperty('LAST_GMAIL_SCAN') || 0) * 1000
  };
}

/** 수정. 카테고리를 바꾸면 그 가맹점 규칙을 학습하고 같은 가맹점의 미분류 거래에도 적용 */
function apiUpdate(key, id, patch) {
  auth_(key);
  var lock = LockService.getScriptLock(); lock.waitLock(20000);
  try {
    var sh = ss_().getSheetByName(SHEET_TX);
    var data = sh.getRange(2, 1, sh.getLastRow() - 1, TX_HEADERS.length).getValues();
    var idx = -1;
    for (var i = 0; i < data.length; i++) if (data[i][COL['ID']] === id) { idx = i; break; }
    if (idx < 0) throw new Error('거래를 찾을 수 없음');
    var map = { category: '카테고리', who: '누구', memo: '메모', merchant: '가맹점', amount: '금액', type: '구분' };
    Object.keys(patch).forEach(function (k) {
      if (map[k]) sh.getRange(idx + 2, COL[map[k]] + 1).setValue(k === 'amount' ? Number(patch[k]) : patch[k]);
    });
    if (patch.category) {
      var merchant = String(patch.merchant || data[idx][COL['가맹점']]).trim();
      if (merchant && merchant !== '(알 수 없음)') {
        learnRule_(merchant, patch.category);
        if (patch.applyAll !== false) {
          for (var j = 0; j < data.length; j++) {
            if (j !== idx && String(data[j][COL['가맹점']]).trim() === merchant && data[j][COL['카테고리']] !== patch.category) {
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
    merchant: t.merchant || '(직접입력)', category: t.category, who: t.who, memo: t.memo, raw: ''
  }, { source: '직접입력', sourceId: '' });
}

function apiDelete(key, id) {
  auth_(key);
  var lock = LockService.getScriptLock(); lock.waitLock(20000);
  try {
    var sh = ss_().getSheetByName(SHEET_TX);
    var ids = sh.getRange(2, COL['ID'] + 1, sh.getLastRow() - 1, 1).getValues();
    for (var i = 0; i < ids.length; i++) if (ids[i][0] === id) { sh.deleteRow(i + 2); bump_(); return true; }
    return false;
  } finally { lock.releaseLock(); }
}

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

/** 대시보드의 '지금 메일 확인' 버튼 */
function apiScanNow(key) {
  auth_(key);
  return scanGmail();
}

/* ───────────── 월간 리포트 메일 ───────────── */

function monthlyReport() {
  var c = getConfig_();
  var data = apiLoad(c.viewKey);
  var now = new Date();
  var start = new Date(now.getFullYear(), now.getMonth() - 1, 1), end = new Date(now.getFullYear(), now.getMonth(), 1);
  var byCat = {}, spend = 0, income = 0, byWho = {};
  data.txs.forEach(function (t) {
    var d = new Date(t.date);
    if (d < start || d >= end) return;
    if (t.type === '수입') { income += t.amount; return; }
    var v = t.type === '취소' ? -t.amount : t.amount;
    spend += v; byCat[t.category] = (byCat[t.category] || 0) + v; byWho[t.who] = (byWho[t.who] || 0) + v;
  });
  var fmt = function (n) { return Math.round(n).toLocaleString('ko-KR') + '원'; };
  var lines = Object.keys(byCat).sort(function (a, b) { return byCat[b] - byCat[a]; })
    .map(function (k) { return '· ' + k + ': ' + fmt(byCat[k]); });
  var ym = start.getFullYear() + '년 ' + (start.getMonth() + 1) + '월';
  var body = ym + ' 가계부 요약\n\n수입: ' + fmt(income) + '\n지출: ' + fmt(spend) + '\n남은 돈: ' + fmt(income - spend) +
    '\n\n사람별\n' + Object.keys(byWho).map(function (k) { return '· ' + k + ': ' + fmt(byWho[k]); }).join('\n') +
    '\n\n카테고리별\n' + lines.join('\n') + '\n\n대시보드: ' + ScriptApp.getService().getUrl() + '?k=' + c.viewKey;
  var to = [c.myEmail, c.partnerEmail].filter(Boolean).join(',');
  MailApp.sendEmail(to, '[우리집 가계부] ' + ym + ' 결산', body);
}
