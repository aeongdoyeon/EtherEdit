/**
 * 문자/알림/메일 텍스트 → 거래 데이터 파서
 * (Apps Script와 Node 테스트 양쪽에서 동작하도록 순수 함수로만 작성)
 */

var KNOWN_ISSUERS = [
  '신한카드', 'KB국민카드', '국민카드', 'KB국민', '삼성카드', '현대카드', '롯데카드', '하나카드',
  '우리카드', 'BC카드', '비씨카드', 'NH농협카드', '농협카드', 'NH카드', '씨티카드', 'IBK기업', 'IBK카드',
  '카카오뱅크', '카카오페이', '토스뱅크', '토스', '케이뱅크', '네이버페이', '페이코',
  '신한은행', 'KB국민은행', '국민은행', '하나은행', '우리은행', '농협은행', 'NH농협', '농협',
  '기업은행', 'SC제일', '새마을금고', '우체국', '신협', '수협', 'iM뱅크', '대구은행', '부산은행', '경남은행', '광주은행'
];

var INCOME_WORDS = /(입금|급여|월급|이자\s*지급|환급|캐시백 ?지급|받았어요|받은 ?돈)/;
var CANCEL_WORDS = /(승인\s*취소|결제\s*취소|취소\s*승인|매출\s*취소|취소완료|환불)/;
var EXPENSE_WORDS = /(승인|결제|출금|이체|사용|자동이체|납부|체크|구매|주문)/;
var NOISE_LINE = /^(누적|잔액|한도|가용|포인트|적립|결제\s*예정|이용\s*가능|문의|고객센터|해외|\(?일시불\)?|\(?\d+\s*개월\)?|할부)/;

function normalizeText_(text) {
  return String(text || '')
    .replace(/\r/g, '')
    .replace(/\[?(Web|웹)\s*발신\]?/gi, '')
    .replace(/\[국외발신\]/g, '')
    .replace(/[ \t ]+/g, ' ')
    .replace(/\n\s*\n+/g, '\n')
    .trim();
}

function toNumber_(s) {
  return Number(String(s).replace(/[^\d]/g, '')) || 0;
}

/** 금액 후보 중 누적/잔액/한도가 아닌 첫 번째 금액 */
function extractAmount_(text) {
  var re = /(-?[\d]{1,3}(?:,\d{3})+|-?\d+)\s*원/g;
  var m;
  while ((m = re.exec(text)) !== null) {
    var before = text.slice(Math.max(0, m.index - 8), m.index);
    if (/(누적|잔액|한도|가용|잔고|포인트|적립|예정)\s*:?\s*$/.test(before)) continue;
    var n = toNumber_(m[1]);
    if (n > 0) return { amount: n, index: m.index, raw: m[0] };
  }
  return null;
}

/** 12/01 13:45, 12.01 13:45, 12월 1일 13:45, 2026-12-01 13:45 */
function extractDateTime_(text, now) {
  now = now || new Date();
  var y = now.getFullYear(), mo, d, h = 12, mi = 0, idx = -1, len = 0, m;
  if ((m = /(20\d{2})[.\-\/년]\s*(\d{1,2})[.\-\/월]\s*(\d{1,2})일?(?:\s*\(?[월화수목금토일]?\)?)?\s*(\d{1,2}):(\d{2})?/.exec(text))) {
    y = +m[1]; mo = +m[2]; d = +m[3]; if (m[4]) { h = +m[4]; mi = +(m[5] || 0); }
    idx = m.index; len = m[0].length;
  } else if ((m = /(\d{1,2})\s*[\/.월]\s*(\d{1,2})\s*일?\s*(\d{1,2}):(\d{2})/.exec(text))) {
    mo = +m[1]; d = +m[2]; h = +m[3]; mi = +m[4];
    idx = m.index; len = m[0].length;
  } else if ((m = /(\d{1,2})\s*[\/.월]\s*(\d{1,2})\s*일?/.exec(text))) {
    mo = +m[1]; d = +m[2]; idx = m.index; len = m[0].length;
  }
  if (!mo || mo > 12 || !d || d > 31) return { date: now, index: -1, length: 0, found: false };
  var date = new Date(y, mo - 1, d, h, mi);
  // 연도가 없는 12/31 문자를 1월에 받은 경우 → 작년
  if (date.getTime() - now.getTime() > 7 * 86400000) date.setFullYear(y - 1);
  return { date: date, index: idx, length: len, found: true };
}

function extractIssuer_(text) {
  var m = /\[([^\]]{2,12})\]/.exec(text);
  for (var i = 0; i < KNOWN_ISSUERS.length; i++) {
    if (text.indexOf(KNOWN_ISSUERS[i]) >= 0) {
      var card = new RegExp(KNOWN_ISSUERS[i].replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '\\s*\\(?(\\d{4})\\)?').exec(text);
      return KNOWN_ISSUERS[i] + (card ? '(' + card[1] + ')' : '');
    }
  }
  return m ? m[1] : '';
}

function extractBalance_(text) {
  var m = /(?:거래\s*후\s*잔액|잔액|잔고)\s*[:：]?\s*([\d,]+)\s*원?/.exec(text);
  return m ? toNumber_(m[1]) : null;
}

/** 계좌번호(마스킹 포함) → "하나은행 ·07507" 형태 */
function extractBankAccount_(text) {
  var m = /(\d{2,6})-[\d*]{2,8}-([\d*]{2,8})(?:-(\d{1,4}))?/.exec(text);
  if (!m) return '';
  // 사업자등록번호·전화번호 등은 제외: 마스킹(*)이 있거나 입출금 문맥일 때만 계좌로 봄
  if (m[0].indexOf('*') < 0 && !/입금|출금|이체|송금|잔액/.test(text)) return '';
  var tail = (m[3] || m[2]).replace(/\*/g, '').slice(-5);
  var bank = '';
  var bm = /(카카오뱅크|토스뱅크|케이뱅크|[가-힣A-Z]{1,6}은행|새마을금고|신협|우체국|농협|수협)/.exec(text);
  if (bm) bank = bm[1];
  return (bank ? bank + ' ' : '') + '·' + (tail || m[1]);
}

/** 계좌번호·날짜·시간·안내문구를 지운 텍스트 */
function stripBankNoise_(s) {
  return String(s || '').replace(/\(주\)|㈜|주식회사/g, ' ')
    .replace(/\d{2,6}-[\d*]{2,8}-[\d*]{2,8}(-\d{1,4})?/g, ' ')
    .replace(/(20)?\d{2}\s*[.\-\/년]\s*\d{1,2}\s*[.\-\/월]\s*\d{1,2}\s*일?\.?/g, ' ')
    .replace(/\d{1,2}:\d{2}(:\d{2})?/g, ' ')
    .replace(/(거래\s*일시|거래\s*일자|거래\s*시간|계좌\s*번호|출금\s*계좌|입금\s*계좌|거래\s*구분|거래\s*금액|입금\s*금액|출금\s*금액|이체\s*금액|고객님|안내|알림|입출금|내역|통지|서비스)/g, ' ')
    .replace(/[\[\]<>]/g, ' ')
    .replace(/\(\s*\)/g, ' ')
    // 짝이 맞는 괄호는 이름의 일부로 둠 (예: 한국맥도날드(유)), 짝 없는 괄호만 지움
    .replace(/\(([^()]*)$/, ' $1').replace(/^([^()]*)\)/, '$1 ');
}

function cleanMerchant_(s) {
  return String(s || '').replace(/\(주\)|㈜|주식회사/g, ' ')
    .replace(/(-?[\d]{1,3}(?:,\d{3})+|-?\d+)\s*원/g, ' ')
    .replace(/(누적|잔액|한도|가용).*$/, ' ')
    .replace(/[가-힣A-Za-z]\*[가-힣A-Za-z]{0,2}(님)?/g, ' ')          // 홍*동 같은 마스킹 이름
    .replace(/\(?(일시불|\d+\s*개월|할부)\)?/g, ' ')
    .replace(/(했어요|했습니다|되었습니다|됐어요|보냈어요|받았어요)/g, ' ')
    .replace(/(승인\s*취소|결제\s*취소|승인|결제|출금|입금|이체|체크|사용|취소|완료|자동이체|국내|해외)/g, ' ')
    .replace(/\(\d{4}\)/g, ' ')
    .replace(/^[\s|:·,\-\/→>_]+|[\s|:·,\-\/→>_]+$/g, '')
    .replace(/\s+/g, ' ')
    .trim();
}

var FWD_APPS = ['하나은행', '하나카드', '토스', '메시지', '뱅크샐러드', '카카오뱅크', '카카오페이', 'KB스타뱅킹', '신한 SOL뱅크', 'SOL페이',
  '삼성카드', '현대카드', 'KB국민카드', '우리WON뱅킹', 'NH스마트뱅킹', '케이뱅크', '네이버페이', '페이코'];

/**
 * 「SMS 자동전달」 메일 풀기: 제목 "[SMS자동전달] 보낸이로부터 새로운 메시지 - 11. 25. 오후 2:10"
 * 본문 끝의 "하나은행필터 111. 25. 오후 2:10…(반복)…20261125오후21410수" 잡음을 제거하고 수신 시각을 꺼냅니다.
 * @return {null|{text, date, app, sender}}
 */
function unwrapForwardedSms(subject, body) {
  var subj = String(subject || '');
  var fm = /^\[SMS\s*자동\s*전달\]\s*(.*?)로부터 새로운 메시지/.exec(subj);
  if (!fm) return null;
  var b = String(body || '').replace(/[\u200b-\u200f\u2060\ufeff]/g, '');
  var date = null;
  var tm = /(20\d{2})(\d{2})(\d{2})(오전|오후)(\d{1,2})(\d{2})(\d{2})[월화수목금토일]\s*$/.exec(b);
  // 끝자리 형식: 날짜 + 오전/오후 + 12시간제 시 + 24시간제 HHMM + 요일  (예: 20261125오후21410수 = 14:10)
  if (tm && +tm[6] < 24 && +tm[7] < 60) date = new Date(+tm[1], +tm[2] - 1, +tm[3], +tm[6], +tm[7]);
  // 제목의 수신 시각 "- 12. 03. 오후 11:59" (끝자리 형식이 깨졌을 때 대비)
  var sm = /(\d{1,2})\.\s*(\d{1,2})\.\s*(오전|오후)\s*(\d{1,2}):(\d{2})/.exec(subj);
  if (sm && (!date || !tm)) {
    var y0 = tm ? +tm[1] : new Date().getFullYear(), h0 = (+sm[4] % 12) + (sm[3] === '오후' ? 12 : 0);
    date = new Date(y0, +sm[1] - 1, +sm[2], h0, +sm[5]);
  }
  var re = new RegExp('(' + FWD_APPS.map(function (a) { return a.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'); }).join('|') + ')?필터 ?1?\\d{1,2}\\. ?\\d{1,2}\\. ?(오전|오후)');
  var cm = re.exec(b);
  var app = '';
  if (cm) { app = cm[1] || ''; b = b.slice(0, cm.index); }
  var sender = fm[1].trim();
  var lines = b.split('\n').map(function (l) { return l.trim(); }).filter(Boolean);
  if (lines.length > 1 && /^[\d\-+ ]{4,}$/.test(lines[0])) lines.shift();   // 첫 줄이 발신번호면 제거
  lines = lines.filter(function (l) { return !/^<제목:/.test(l) && l !== '이미지'; });
  return { text: lines.join('\n'), date: date, app: app === '메시지' ? '' : app, sender: sender };
}

var FX_DEFAULT = { USD: 1400, EUR: 1500, JPY: 9.5, CNY: 195, GBP: 1800 };

/** 카드 짧은 이름 "삼성3682해외승인", "신한법인(2189)승인", "KB국민카드1234승인" → "삼성카드(3682)" */
function extractCardShort_(t) {
  var m = /(신한|삼성|현대|롯데|하나|우리|KB국민|국민|KB|농협|NH|BC|비씨|씨티|IBK)\s*(카드)?\s*(법인|체크|개인)?\s*\(?(\d{4})\)?\s*(해외)?\s*(승인|취소)/.exec(t);
  if (!m) return '';
  var name = m[1].replace(/^국민$/, 'KB국민').replace(/^KB$/, 'KB국민').replace(/^비씨$/, 'BC');
  return name + (m[3] === '법인' ? '법인' : '카드') + '(' + m[4] + ')';
}

/** 알려진 문자/알림 형식별 전용 해석. 못 알아보면 null */
function parseKnownFormats_(t) {
  var m;
  // 하나은행 등: "출금 51,420원 현대해상11-019 잔액 390,127원"
  if ((m = /(입금|출금|이체|송금)\s*([\d,]+)\s*원\s*([^\n]*?)\s*잔액\s*([\d,]+)\s*원/.exec(t))) {
    return { type: m[1] === '입금' ? '수입' : '지출', amount: toNumber_(m[2]), merchant: m[3], balance: toNumber_(m[4]), bank: true };
  }
  // 애큐온 등: "[애큐온저축은행]12월04일00:24\n0021***345**03\n김도연힉스필드\n입금1,463\n잔액41,614,070" (금액 뒤 '원' 없음)
  if ((m = /([^\n]*)\n\s*(입금|출금)\s*([\d,]+)\s*원?\s*\n\s*잔액\s*([\d,]+)/.exec(t))) {
    return { type: m[2] === '입금' ? '수입' : '지출', amount: toNumber_(m[3]), merchant: m[1], balance: toNumber_(m[4]), bank: true,
      account: /애큐온/.test(t) ? '애큐온저축은행' : '' };
  }
  // 토스 이체: "99,729원 입금\n김도연 보험 → 내 토스뱅크 통장"
  if ((m = /([\d,]+)\s*원\s*(입금|출금|송금|이체)[^\n]*\n\s*([^\n→]+?)\s*→\s*([^\n]+)/.exec(t))) {
    var inc = m[2] === '입금';
    return { type: inc ? '수입' : '지출', amount: toNumber_(m[1]), merchant: inc ? m[3] : m[4], account: /토스뱅크/.test(t) ? '토스뱅크' : '', bank: true };
  }
  // 토스: "토스뱅크 모임통장에서 삼성카드로 974,909원이 출금됐어요." (요금납부)
  if ((m = /([^\n.]*?)\s*(?:통장|계좌)에서\s*([^\n]+?)(?:으로|로)\s*([\d,]+)\s*원이?\s*(출금|이체|송금)/.exec(t))) {
    return { type: '지출', amount: toNumber_(m[3]), merchant: m[2].trim(), account: tossAcct_(t, m[1]), bank: true };
  }
  // 토스: "내 토스뱅크 통장에서 22,840원이 출금됐어요. DB손06611"
  if ((m = /([^\n.]*?)\s*(?:통장|계좌)에서\s*([\d,]+)\s*원이?\s*(출금|이체|송금)\S*\s*\.?\s*([^\n]*)/.exec(t))) {
    return { type: '지출', amount: toNumber_(m[2]), merchant: m[4] || m[1], account: tossAcct_(t, m[1]), bank: true };
  }
  // 토스: "최령기님이 보낸 2,000,000원이 내 저축은행 계좌로 입금됐어요."
  if ((m = /([^\n]+?)님이\s*보낸\s*([\d,]+)\s*원이?\s*(?:내\s*)?([^\n]*?)\s*(?:계좌|통장)(?:으)?로\s*입금/.exec(t))) {
    return { type: '수입', amount: toNumber_(m[2]), merchant: m[1].trim(), account: m[3].trim(), bank: true };
  }
  // 토스: "저축은행 계좌에 300,000원 입금됐어요."
  if ((m = /([^\n.]*?)\s*(?:통장|계좌)(?:으)?로?에?\s*([\d,]+)\s*원이?\s*입금/.exec(t))) {
    return { type: '수입', amount: toNumber_(m[2]), merchant: '보낸 사람 모름', account: m[1].replace(/^내\s*/, '') || '', bank: true };
  }
  // 카카오페이 톡: "결제금액: 43,980원 / 결제수단: 하나카드 / 구매처: 카카오모빌리티"
  if ((m = /(?:결제|주문)\s*금액\s*[:：]\s*([\d,]+)\s*원/.exec(t)) && /구매처\s*[:：]/.test(t)) {   // 「주문금액 : 41,310원」도
    var shop = /구매처\s*[:：]\s*([^\n]+)/.exec(t), via = /결제\s*수단\s*[:：]\s*([^\n]+)/.exec(t);
    return { type: /결제가?\s*취소|취소\s*(완료|되었|됐)/.test(t.split('*')[0]) ? '취소' : '지출', amount: toNumber_(m[1]),
      merchant: shop ? shop[1].trim() : '', account: via ? via[1].trim() : '카카오페이' };
  }
  // 하나카드 자동납부: "[하나카드] 자동납부 요금 정상승인 안내\n[LG U+ 통신요금 자동] 자동납부 요금 정상승인 안내 85,000원"
  if ((m = /\[([^\]\n]+?)\]\s*자동\s*납부\s*요금\s*(정상\s*승인|승인\s*취소|취소)[^\n]*?([\d,]+)\s*원/.exec(t)) && !/카드$/.test(m[1].trim())) {
    var card6 = (/\[(\S*카드)\]/.exec(t) || [])[1] || '';
    return { type: /취소/.test(m[2]) ? '취소' : '지출', amount: toNumber_(m[3]), merchant: m[1].replace(/\s*자동$/, '').trim(), account: card6 };
  }
  // 하나카드: "(결제) 2,000원\n바나프레소강남세브란스점 / 체크(일시불,1*8*) / 11.25 10:34"
  if ((m = /\((결제|승인|취소)\)\s*([\d,]+)\s*원\s*\n\s*([^\n/]+?)\s*\/\s*(체크|신용)?[^\n]*/.exec(t))) {
    return { type: m[1] === '취소' ? '취소' : '지출', amount: toNumber_(m[2]), merchant: m[3], account: '하나카드' + (m[4] === '체크' ? '(체크)' : '') };
  }
  // 토스 카드 알림: "2,000원 결제\n하나체크 | 바나프레소강남세브란스점(일시불)"
  if ((m = /([\d,]+)\s*원\s*(결제|승인|취소|결제\s*취소)\s*\n\s*([^\n|]+?)\s*\|\s*([^\n]+)/.exec(t))) {
    var card = m[3].trim();
    return { type: /취소/.test(m[2]) ? '취소' : '지출', amount: toNumber_(m[1]), merchant: m[4],
      account: card.replace(/^하나체크$/, '하나카드(체크)').replace(/^(\S+)체크$/, '$1카드(체크)') };
  }
  // 해외 승인: "삼성3682해외승인 김*연\nUSD 220.00\n12/01 00:00 ANTHROPIC,PBC"
  // 해외 결제를 원화로 한 경우: "삼성3682해외승인 김*연 KRW 5,940 12/03 23:59 TRIPOAI"
  if ((m = /KRW\s*([\d,]+)/.exec(t)) && /승인|결제/.test(t) && !/[\d,]+\s*원/.test(t)) {
    return { type: /취소/.test(t) ? '취소' : '지출', amount: toNumber_(m[1]) };
  }
  if ((m = /(USD|EUR|JPY|CNY|GBP)\s*([\d,]+(?:\.\d+)?)/.exec(t)) && /승인|결제/.test(t) && !/[\d,]+\s*원/.test(t)) {
    return { type: /취소/.test(t) ? '취소' : '지출', fx: { cur: m[1], value: Number(m[2].replace(/,/g, '')) } };
  }
  return null;
}

/**
 * 문자/푸시 알림 1건 파싱.
 * @return {null|{type:'지출'|'수입'|'취소', amount, date, merchant, account, raw}}
 */
function parseMessage(text, opts) {
  opts = opts || {};
  var raw = String(text || '');
  var t = normalizeText_(raw);
  if (!t) return null;
  if (/(인증번호|승인번호\s*\d{6}\s*입력|광고|\(광고\)|무료수신거부|대출\s*가능|한도\s*조회)/.test(t) && !/승인\s+[\d,]+원/.test(t)) return null;
  // 카드사의 「결제대금이 출금되었습니다」는 통장 출금 문자와 같은 돈 → 거래로 넣지 않음
  // 「12월 결제금액 974,909원 12/14출금완료」(삼성카드)도 같음
  if (/결제\s*(대금|금액)[^\n]{0,30}(출금|결제)\s*(되었|됐|완료)|결제일\s*출금\s*내역/.test(t)) return null;
  // "결제예정금액", "출금할 예정이에요" 같은 예고 알림은 실제 거래가 아님
  if (/예정\s*(금액|이에요|입니다|돼요|일)|할\s*예정|될\s*예정|결제일을 알려/.test(t) && !/승인|완료|됐어요|되었습니다/.test(t)) return null;
  t = t.normalize ? t.normalize('NFKC') : t;

  var known = parseKnownFormats_(t);
  if (known) {
    var dtk = extractDateTime_(t, opts.now);
    var amountK = known.amount;
    if (amountK === 1 && known.bank && !known.fx) return null;   // 계좌 확인용 1원
    var memo = '';
    if (known.fx) {
      var rate = (opts.fx && opts.fx[known.fx.cur]) || FX_DEFAULT[known.fx.cur] || 1;
      amountK = Math.round(known.fx.value * rate);
      memo = known.fx.cur + ' ' + known.fx.value.toFixed(2) + ' (환율 ' + rate + ' 적용, 실제 청구액과 다를 수 있음)';
    }
    var merchK = known.merchant;
    if (merchK == null && dtk.found) merchK = t.slice(dtk.index + dtk.length).split('\n')[0];
    merchK = cleanMerchant_(stripBankNoise_(String(merchK || ''))).replace(/\(?(일시불|\d+\s*개월)\)?/g, '').trim();
    var acctK = known.account || extractCardShort_(t) || extractBankAccount_(t) || extractIssuer_(t);
    return {
      type: known.type, amount: amountK, date: dtk.date, dateFound: dtk.found, merchant: merchK.slice(0, 40) || '(알 수 없음)', account: acctK,
      raw: raw, balance: known.bank ? (known.balance || null) : null, counterparty: known.bank ? merchK : '', memo: memo
    };
  }

  var amt = extractAmount_(t);
  if (!amt || (amt.amount === 1 && /입금|출금|송금|이체/.test(t))) return null;   // 계좌 확인용 1원

  var type;
  if (CANCEL_WORDS.test(t)) type = '취소';
  else if (INCOME_WORDS.test(t) && !/출금|결제|승인/.test(t)) type = '수입';
  else if (EXPENSE_WORDS.test(t)) type = '지출';
  else if (opts.assumeExpense) type = '지출';
  else return null;

  var dt = extractDateTime_(t, opts.now);
  var account = extractCardShort_(t) || extractIssuer_(t);

  // 가맹점: ① 날짜/시간 뒤 텍스트 → ② 금액 뒤 텍스트 → ③ 남은 줄 중 마지막 의미있는 줄
  var merchant = '';
  // 앱 푸시 문장형: "스타벅스에서 12,500원 결제했어요", "김철수님에게 30,000원 보냈어요"
  var sent = /([^\n|:]{1,30}?)\s*(?:에서|님?에게|님?께|으로부터|님?으로부터)\s*[\d,]+\s*원/.exec(t);
  if (sent) merchant = cleanMerchant_(sent[1].replace(/^.*(카카오페이|네이버페이|토스|페이코|KB Pay|SOL페이)\s*/, ''));
  // 페이 앱 푸시: "[결제완료] 쿠팡 27,640원", "쿠팡(주) 8,200원 결제되었습니다" → 금액 앞 같은 줄
  if (!merchant) {
    var ls = t.lastIndexOf('\n', amt.index) + 1, le = t.indexOf('\n', amt.index); if (le < 0) le = t.length;
    var post = t.slice(amt.index + amt.raw.length, le);
    if (/^\s*(결제|승인|사용|$)/.test(post)) {
      var pre = t.slice(ls, amt.index).replace(/\[[^\]]*\]/g, ' ').replace(/결제\s*완료|결제|승인|PAYCO|페이코/gi, ' ');
      for (var q = 0; q < KNOWN_ISSUERS.length; q++) pre = pre.split(KNOWN_ISSUERS[q]).join(' ');
      pre = cleanMerchant_(pre.replace(/\(주\)|㈜/g, '').trim());
      if (pre && !NOISE_LINE.test(pre) && !/^\d[\d\/.: ]*$/.test(pre)) merchant = pre;
    }
  }
  if (!merchant && dt.found) {
    var after = t.slice(dt.index + dt.length).split(/\n/);
    for (var i = 0; i < after.length && !merchant; i++) {
      if (NOISE_LINE.test(after[i].trim())) continue;
      merchant = cleanMerchant_(after[i]);
    }
  }
  if (!merchant) {
    var tail = t.slice(amt.index + amt.raw.length).split(/\n/)[0];
    merchant = cleanMerchant_(tail);
  }
  if (!merchant) {
    var lines = t.split(/\n/).map(function (l) { return l.trim(); }).filter(function (l) {
      return l && !NOISE_LINE.test(l) && l.indexOf(amt.raw) < 0;
    });
    for (var j = lines.length - 1; j >= 0 && !merchant; j--) {
      var c = cleanMerchant_(lines[j].replace(/\[[^\]]*\]/g, ''));
      for (var k = 0; k < KNOWN_ISSUERS.length; k++) c = c.split(KNOWN_ISSUERS[k]).join('').trim();
      if (c && !/^\d[\d\/.: ]*$/.test(c)) merchant = c;
    }
  }
  if (account) merchant = merchant.split(account.replace(/\(\d{4}\)$/, '')).join('').trim();
  merchant = cleanMerchant_(stripBankNoise_(merchant)).replace(/^\[[^\]]*\]\s*/, '').slice(0, 40) || '(알 수 없음)';
  var acct = extractBankAccount_(t);
  if (acct && (!account || !/카드/.test(account))) account = acct;
  var isBank = /입금|출금|이체|송금/.test(t) && !/카드/.test(account);

  return { type: type, amount: amt.amount, date: dt.date, dateFound: dt.found, merchant: merchant, account: account, raw: raw,
    // 법인카드(한도 충전식)는 문자에 남은 한도가 「잔액」으로 옴
    balance: isBank || /법인/.test(account) ? extractBalance_(t) : null, counterparty: isBank ? merchant : '' };
}

/**
 * 메일 1건 파싱: 라벨형("가맹점명: ○○", "결제금액: 12,000원") 우선, 실패 시 문자 파서로.
 */
function parseEmail(subject, body, fromName, opts) {
  opts = opts || {};
  var fwd = unwrapForwardedSms(subject, body);
  if (fwd) {
    var p0 = parseMessage(fwd.text, opts);
    if (!p0) return null;
    var inText = extractDateTime_(normalizeText_(fwd.text), opts.now);
    var hasTime = /\d{1,2}:\d{2}/.test(fwd.text) && inText.found;
    if (fwd.date && !hasTime) p0.date = fwd.date;        // 본문에 시각이 없을 때만 문자 받은 시각 사용
    if (!p0.account) p0.account = fwd.app || '';
    else if (/^·/.test(p0.account) && fwd.app) p0.account = fwd.app + ' ' + p0.account;   // "·07507" → "하나은행 ·07507"
    p0.via = '문자';
    return p0;
  }
  var text = normalizeText_(String(subject || '') + '\n' + String(body || '').slice(0, 6000));
  if (/(광고|newsletter|뉴스레터|이벤트 안내|혜택 안내|unsubscribe)/i.test(subject || '') &&
      !/(승인|결제|영수증|주문|입금|출금)/.test(subject || '')) return null;

  // 앱스토어 영수증은 카드 결제 문자로 이미 잡히므로 거래로 넣지 않음 (구독 정보로만 사용)
  if (/Google Play|App Store|앱스토어/.test(String(fromName || '') + ' ' + String(subject || '')) && /영수증|receipt|정기 결제|구독/i.test(text)) return null;
  var amountRe = /(?:총\s*결제\s*금액|최종\s*결제\s*금액|결제\s*금액|승인\s*금액|이용\s*금액|거래\s*금액|청구\s*금액|입금\s*금액|출금\s*금액|이체\s*금액|송금\s*금액|입금액|출금액|주문\s*금액|합계)\s*[:：*]?\s*\*?\s*(?:KRW|₩)?\s*([\d,]+)\s*원?/;
  var am = amountRe.exec(text);
  if (am && toNumber_(am[1]) > 0) {
    // 라벨 우선순위대로 찾기 (가맹점·판매자가 먼저)
    var labels = ['이용\\s*가맹점', '가맹점\\s*명', '가맹점', '판매자', '상호\\s*명', '상호', '사용처', '받는\\s*분', '받는\\s*사람', '보낸\\s*분', '보낸\\s*사람',
      '입금자\\s*명?', '입금\\s*인', '예금주', '적요', '거래\\s*내용', '상대\\s*계좌\\s*예금주', '거래처', '구매\\s*상품', '상품명'];
    var mm = null;
    for (var li = 0; li < labels.length && !mm; li++) mm = new RegExp('(?:^|[\\s\\n])' + labels[li] + '\\s*[:：]?\\s*([^\\n<]{1,40})').exec(text);
    var dt = extractDateTime_(text, opts.now);
    var subj = String(subject || '');
    var firstIn = text.search(/입금/), firstOut = text.search(/출금|이체|송금|자동이체|납부/);
    var isCancel = /취소|환불/.test(subj) || /(승인|결제|주문)\s*취소\s*(완료|되었|됐)|환불\s*(완료|되었|됐|처리)/.test(text);
    var type = isCancel ? '취소'
      : /입금|급여|환급/.test(subj) && !/출금/.test(subj) ? '수입'
      : /출금|이체|송금|결제|승인/.test(subj) ? '지출'
      : (firstIn >= 0 && (firstOut < 0 || firstIn < firstOut)) ? '수입' : '지출';
    var merchant = mm ? cleanMerchant_(stripBankNoise_(mm[1])) : '';
    if (!merchant) merchant = String(fromName || '').replace(/["<>]/g, '').replace(/\s*(고객센터|알림|no-?reply).*$/i, '').trim();
    var bankAcct = extractBankAccount_(text);
    var payCard = /결제\s*카드\s*[:：]?\s*([^\s\n]{2,15})/.exec(text);
    var issuer = payCard ? payCard[1] : extractIssuer_(text);
    var account = (issuer && (/카드|VISA|MASTER|AMEX/i.test(issuer) || payCard)) ? issuer : (bankAcct || issuer || String(fromName || ''));
    var isBank = !/카드/.test(account);
    return {
      type: type, amount: toNumber_(am[1]), date: dt.date,
      merchant: merchant.slice(0, 40) || '(알 수 없음)', account: account,
      balance: extractBalance_(text), counterparty: isBank ? merchant : '',
      raw: String(subject || '')
    };
  }
  var p = parseMessage(text, opts);
  if (p) {
    if (p.merchant === '(알 수 없음)' && fromName) p.merchant = String(fromName).replace(/["<>]/g, '').trim();
    p.raw = String(subject || '');
  }
  return p;
}

/* ───────────── 자동 분류 ───────────── */

var DEFAULT_CATEGORY_RULES = {
  '식비': ['배달의민족', '배민', '요기요', '쿠팡이츠', '맥도날드', '버거킹', '롯데리아', '맘스터치', 'KFC', '김밥', '분식', '치킨', '피자', '식당', '한식', '중식', '일식', '국밥', '고기', '반점', '푸드', '도시락', '서브웨이', 'bhc', 'BBQ', '교촌'],
  '카페/간식': ['스타벅스', '투썸', '이디야', '메가커피', '메가MGC', '컴포즈', '빽다방', '폴바셋', '할리스', '커피', '카페', '베이커리', '파리바게뜨', '뚜레쥬르', '배스킨', '던킨', '설빙'],
  '장보기': ['이마트', '홈플러스', '롯데마트', '코스트코', '트레이더스', '마트', '농협하나로', '하나로마트', 'GS더프레시', '노브랜드', '마켓컬리', '컬리', 'SSG', '오아시스'],
  '편의점': ['GS25', 'CU', '씨유', '세븐일레븐', '이마트24', '미니스톱'],
  '온라인쇼핑': ['쿠팡', '11번가', 'G마켓', '지마켓', '옥션', '위메프', '티몬', '무신사', '29CM', '에이블리', '지그재그', '알리', 'AliExpress', 'Temu', '테무', '네이버페이', '스마트스토어', '오늘의집'],
  '교통': ['택시', '카카오T', '카카오모빌리티', '티머니', '교통', '지하철', '버스', '코레일', 'KTX', 'SRT', '고속버스', '타다', '쏘카', '그린카'],
  '자동차': ['주유', '주유소', 'SK에너지', 'GS칼텍스', 'S-OIL', '에쓰오일', '현대오일뱅크', '충전소', '하이패스', '주차', '파킹', '세차', '자동차보험'],
  '주거/공과금': ['관리비', '전기', '한전', '가스', '도시가스', '수도', '월세', '임대료'],
  '통신': ['SKT', 'SK텔레콤', 'KT', 'LG유플러스', 'LGU+', 'LG U+', '알뜰폰', '통신'],
  '구독': ['구독료', '구독', '정기결제', '멤버십', '넷플릭스', 'NETFLIX', '유튜브', 'YouTube', '디즈니', '왓챠', '티빙', '웨이브', '멜론', '지니', '스포티파이', 'Spotify', 'Apple', '애플', 'Google', '구글', 'Claude', 'Anthropic', 'OpenAI', 'ChatGPT', '쿠팡와우', '네이버플러스',
    'HIGGSFIELD', 'MESHY', 'GAMMA', 'TRIPO', 'MIDJOURNEY', 'RUNWAY', 'SUNO', 'CURSOR', 'PERPLEXITY', 'NOTION', 'FIGMA', 'CANVA', 'ADOBE',
    'GITHUB', 'ELEVENLABS', 'KLING', 'GOOGLE ONE', 'MS365', 'MICROSOFT', '왓챠', '밀리의서재', '리디'],
  '의료/건강': ['병원', '의원', '약국', '의학', '치과의원', '검진', '치과', '한의원', '내과', '안과', '피부과', '정형외과', '소아과', '헬스', '필라테스', '요가'],
  '생활/쇼핑': ['다이소', '올리브영', '이케아', 'IKEA', '롭스', '세탁', '미용실', '헤어', '네일', '백화점', '아울렛'],
  '문화/여가': ['CGV', '메가박스', '롯데시네마', '영화', '서점', '교보문고', '예스24', '알라딘', '공연', '티켓', '인터파크', '여행', '호텔', '숙박', '야놀자', '여기어때', '에어비앤비', '항공'],
  '교육': ['학원', '교육', '강의', '클래스101', '인프런', '유데미'],
  '반려동물': ['퓨리나', '네슬레', '펫', '사료', '동물병원', '고양이', '강아지', '어바웃펫', '펫프렌즈'],
  '경조사/선물': ['축의', '부의', '조의', '선물하기', '꽃', '플라워'],
  '보험/금융': ['보험', '생명', '화재', '해상', '손해', 'DB손', '메리츠', '에이비엘', '라이나', 'AIA', '흥국', '교보', '한화손', '수수료', '대출'],
  '저축/투자': ['적금', '정기예금', '예금', '청약', '증권', '투자', '연금', 'ISA', '펀드', 'CMA', '저축', '파킹통장']
};

var INCOME_RULES = { '월급': ['급여', '월급', '상여', '성과급', '보너스', '인센티브'], '이자/환급': ['이자', '환급', '캐시백', '배당', '결산', '포인트전환'] };

/**
 * @param {string} merchant
 * @param {Array<[string,string]>} learnedRules 사용자 학습 규칙 [키워드, 카테고리] (우선 적용)
 */
function categorize(merchant, type, learnedRules) {
  var m = String(merchant || '');
  var lower = m.toLowerCase();
  learnedRules = learnedRules || [];
  // 긴 키워드부터 매칭 (구체적인 규칙 우선)
  var sorted = learnedRules.slice().sort(function (a, b) { return String(b[0]).length - String(a[0]).length; });
  for (var i = 0; i < sorted.length; i++) {
    if (sorted[i][0] && lower.indexOf(String(sorted[i][0]).toLowerCase()) >= 0) return sorted[i][1];
  }
  if (type === '수입') {
    if (/본인확인|계좌개설|인증|^토스\d+$|^\d{4,8}$/.test(m.trim())) return '내부이동';   // 1원 인증 입금
    for (var ic in INCOME_RULES) {
      if (INCOME_RULES[ic].some(function (k) { return lower.indexOf(k.toLowerCase()) >= 0; })) return ic;
    }
    // 가게에서 돈이 들어온 경우 = 환불
    for (var rc in DEFAULT_CATEGORY_RULES) {
      if (rc !== '수입' && DEFAULT_CATEGORY_RULES[rc].some(function (k) { return k.length > 2 && lower.indexOf(k.toLowerCase()) >= 0; })) return '이자/환급';
    }
    return '기타수입';
  }
  var best = null, bestLen = 0;
  for (var cat in DEFAULT_CATEGORY_RULES) {
    if (cat === '수입') continue;
    var kws = DEFAULT_CATEGORY_RULES[cat];
    for (var j = 0; j < kws.length; j++) {
      var kw = kws[j].toLowerCase();
      // 2글자 이하 영문 키워드(CU, KT 등)는 단어 경계로만 매칭
      var hit = kw.length <= 3 && /^[a-z+]+$/.test(kw)
        ? new RegExp('(^|[^a-z])' + kw.replace('+', '\\+') + '([^a-z]|$)').test(lower)
        : lower.indexOf(kw) >= 0;
      if (hit && kw.length > bestLen) { best = cat; bestLen = kw.length; }
    }
  }
  return best || '미분류';
}


/* ───────────── 예정 알림 (카드 결제예정금액, 자동납부 예정) ───────────── */

/**
 * "12월 01일 결제예정금액은 100,400원", "오늘 메리츠화재 외 2곳에서 107,338원 출금할 예정" 같은 예고 알림
 * @return {null|{kind:'카드대금'|'자동납부', name, amount, dueDate}}
 */
/** 토스 출금 알림의 통장 이름: 「김*연님, 웨딩통장 모임통장」, 「토스뱅크 모임통장」 → 토스뱅크 모임통장 (같은 돈의 두 알림이 같은 통장으로 보이게) */
function tossAcct_(t, a) {
  a = String(a || '').replace(/^[^\n,]*님,\s*/, '').replace(/^내\s*/, '').trim();
  if (/모임/.test(a) && /토스/.test(t)) return '토스뱅크 모임통장';
  if (/토스뱅크/.test(a) || (!a && /토스뱅크/.test(t))) return '토스뱅크';
  return a;
}

function parseNotice(text, ref) {
  var t = String(text || '').replace(/\s+/g, ' ');
  ref = ref || new Date();
  var m;
  if ((m = /(\S*카드)[^.]{0,40}?(\d{1,2})월\s*(\d{1,2})일\s*결제\s*예정\s*금액은?\s*([\d,]+)\s*원/.exec(t)) ||
      (m = /(\S*카드)\s*결제\s*예정\s*금액[^\d]{0,30}?(\d{1,2})월\s*(\d{1,2})일[^\d]{0,20}?([\d,]+)\s*원/.exec(t))) {
    var due = new Date(ref.getFullYear(), +m[2] - 1, +m[3]);
    if (due.getTime() < ref.getTime() - 60 * 86400000) due.setFullYear(due.getFullYear() + 1);
    return { kind: '카드대금', name: m[1].replace(/^\[|\]$/g, ''), amount: toNumber_(m[4]), dueDate: due };
  }
  // 국민카드 문자: "[KB국민카드]김*연님 12/22 결제금액 27,890원(연회비 20,000원 포함) (12/11기준)"
  // 삼성카드 카톡: "[삼성카드]12/13결제금액 974,909원 (12/14출금,12/04기준)" → 출금일(괄호 안)을 예정일로
  if ((m = /\[?(\S*카드)\]?\s*(?:\S+님\s*)?(\d{1,2})\/(\d{1,2})\s*결제\s*금액:?\s*([\d,]+)\s*원(?:\s*\(\s*(\d{1,2})\/(\d{1,2})\s*출금)?/.exec(t)) && /출금|기준|결제\s*예정/.test(t)) {
    var dm = m[5] ? +m[5] : +m[2], dd = m[6] ? +m[6] : +m[3];
    var due3 = new Date(ref.getFullYear(), dm - 1, dd);
    if (due3.getTime() < ref.getTime() - 60 * 86400000) due3.setFullYear(due3.getFullYear() + 1);
    return { kind: '카드대금', name: m[1].replace(/^\[|\]$/g, ''), amount: toNumber_(m[4]), dueDate: due3 };
  }
  // 삼성카드 앱(모니모) 명세서: "[삼성카드] 12월 명세서가 도착했어요 ■ 결제일 12월 13일 (12월14일 출금) ■ 결제금액 974,909원"
  if ((m = /결제일\s*(\d{1,2})월\s*(\d{1,2})일\s*(?:\(\s*(\d{1,2})월\s*(\d{1,2})일\s*출금\s*\))?[\s\S]{0,20}?결제\s*금액\s*:?\s*([\d,]+)\s*원/.exec(t)) && /명세서|결제\s*금액\s*안내|카드/.test(t)) {
    var card5 = (/\[?(\S*카드)\]?/.exec(t) || [])[1] || '카드';
    var due5 = new Date(ref.getFullYear(), (m[3] ? +m[3] : +m[1]) - 1, m[4] ? +m[4] : +m[2]);
    if (due5.getTime() < ref.getTime() - 60 * 86400000) due5.setFullYear(due5.getFullYear() + 1);
    return { kind: '카드대금', name: card5.replace(/^\[|\]$/g, ''), amount: toNumber_(m[5]), dueDate: due5 };
  }
  // 카카오페이 청구서: "청구서가 도착했어요. - 청구서명 : 2027년 01월 이용대금명세서 - 결제금액 : 282,664원 - 결제일 : 2027.01.04"
  if ((m = /청구서가?\s*도착[\s\S]{0,120}?결제\s*금액\s*[:：]\s*([\d,]+)\s*원[\s\S]{0,40}?결제일\s*[:：]\s*(\d{4})[.\-\/]\s*(\d{1,2})[.\-\/]\s*(\d{1,2})/.exec(t))) {
    var who7 = /카카오페이/.test(t) ? '카카오페이' : ((/\[?(\S*카드)\]?/.exec(t) || [])[1] || '청구서');
    return { kind: '카드대금', name: who7, amount: toNumber_(m[1]), dueDate: new Date(+m[2], +m[3] - 1, +m[4]) };
  }
  // 카카오뱅크: "(3397) 카드로 이용하신 11월 후불교통 이용대금 71,450원이 12/10 출금될 예정입니다"
  if ((m = /(\d{1,2})월\s*(후불\s*교통|교통)?\s*이용\s*대금\s*:?\s*([\d,]+)\s*원이?\s*(\d{1,2})[\/.월]\s*(\d{1,2})일?\s*(?:에\s*)?출금\s*될?\s*예정/.exec(t))) {
    var bank = (/(카카오뱅크|토스뱅크|케이뱅크|\S*카드)/.exec(t) || [])[1] || '카드';
    var due4 = new Date(ref.getFullYear(), +m[4] - 1, +m[5]);
    if (due4.getTime() < ref.getTime() - 60 * 86400000) due4.setFullYear(due4.getFullYear() + 1);
    return { kind: '카드대금', name: bank + (m[2] ? ' 후불교통' : ''), amount: toNumber_(m[3]), dueDate: due4 };
  }
  if ((m = /(오늘|내일)\s*(.+?)에서\s*([\d,]+)\s*원[을를]?\s*출금할\s*예정/.exec(t))) {
    var d2 = new Date(ref.getFullYear(), ref.getMonth(), ref.getDate() + (m[1] === '내일' ? 1 : 0));
    return { kind: '자동납부', name: m[2].trim(), amount: toNumber_(m[3]), dueDate: d2 };
  }
  return null;
}

/* ───────────── 구독 비서: 구독 시작·갱신·해지 메일 해석 ───────────── */

var EN_MONTHS = { jan: 1, feb: 2, mar: 3, apr: 4, may: 5, jun: 6, jul: 7, aug: 8, sep: 9, oct: 10, nov: 11, dec: 12 };
var KDATE = '((?:20\\d{2})\\s*[.년-]\\s*\\d{1,2}\\s*[.월-]\\s*\\d{1,2}\\s*[.일]?|\\d{1,2}월\\s*\\d{1,2}일|(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\\.?\\s+\\d{1,2},?\\s+20\\d{2}|\\d{1,2}(?:st|nd|rd|th)?\\s+(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\\.?\\s+20\\d{2})';

/** "2026. 12. 6." "2026년 12월 1일" "12월 2일" "December 30, 2026" → Date */
function parseAnyDate(str, ref) {
  ref = ref || new Date();
  var s = String(str || ''), m;
  if ((m = /(20\d{2})\s*[.년-]\s*(\d{1,2})\s*[.월-]\s*(\d{1,2})/.exec(s))) return new Date(+m[1], +m[2] - 1, +m[3]);
  if ((m = /(\d{1,2})월\s*(\d{1,2})일/.exec(s))) {
    var d = new Date(ref.getFullYear(), +m[1] - 1, +m[2]);
    if (d.getTime() < ref.getTime() - 180 * 86400000) d.setFullYear(d.getFullYear() + 1);
    return d;
  }
  if ((m = /(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\.?\s+(\d{1,2}),?\s+(20\d{2})/i.exec(s))) return new Date(+m[3], EN_MONTHS[m[1].toLowerCase()] - 1, +m[2]);
  if ((m = /(\d{1,2})(?:st|nd|rd|th)?\s+(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\.?\s+(20\d{2})/i.exec(s))) return new Date(+m[3], EN_MONTHS[m[2].toLowerCase()] - 1, +m[1]);
  return null;
}

var SUB_SENDER_NAMES = { 'anthropic': 'Claude', 'openai': 'ChatGPT', 'chatgpt': 'ChatGPT' };

/** 구독 이름 → 묶음 키 (첫 영문/한글 단어, 소문자). "Tripo - AI 3D Model Generator" → "tripo" */
function subKey(name) {
  var m = /[A-Za-z0-9]+|[가-힣]+/.exec(String(name || ''));
  return m ? m[0].toLowerCase() : String(name || '').toLowerCase();
}

function cleanSubName_(s) {
  return String(s || '').replace(/^.*?Google Play를 통해 제공하는\s*/, '').replace(/^.*?에서\s+/, '')
    .replace(/\s*\((?:Basic|Standard|Pro|Premium)[^)]*\)\s*$/i, '').replace(/[*"“”]/g, '').replace(/\s+/g, ' ').trim().slice(0, 50);
}

/**
 * 구독 관련 메일이면 {key, service, status:'active'|'canceling', amount, currency, period, nextDate, endDate, note, estimated}
 * 아니면 null. (마케팅 메일은 구체적인 날짜·문구가 있을 때만 인정)
 */
function parseSubscription(subject, body, fromName, msgDate) {
  var subj = String(subject || ''), t = (subj + '\n' + String(body || '')).replace(/[​-‏͏⁠﻿]/g, '').replace(/\s+/g, ' ');
  var from = String(fromName || '').replace(/["<>]/g, '').trim();
  var ref = msgDate || new Date();
  var senderName = SUB_SENDER_NAMES[from.toLowerCase()] || from;
  var r = null, m;
  var re = function (src, flags) { return new RegExp(src.replace(/DATE/g, KDATE), flags || ''); };

  // ── 해지·종료 예정 ──
  if ((m = re('(?:제공하는\\s*)?([^.。]{2,60}?)\\s*구독이\\s*DATE에\\s*취소됩니다').exec(t))) {
    r = { service: cleanSubName_(m[1]), status: 'canceling', endDate: parseAnyDate(m[2], ref) };
  } else if ((m = re('([A-Za-z가-힣0-9][^.。]{1,60}?)\\s*(?:\\([^)]*\\))?\\s*정기\\s*결제가\\s*DATE에\\s*종료됩니다').exec(t))) {
    r = { service: cleanSubName_(m[1].replace(/^.*?님[.,]?\s*/, '')), status: 'canceling', endDate: parseAnyDate(m[2], ref) };
  } else if ((m = re('([A-Z][A-Za-z0-9+]*(?:\\s[A-Za-z0-9+\\-]+){0,4})\\s*구독은\\s*갱신되지\\s*않고\\s*취소될\\s*예정[^.]*?DATE까지').exec(t))) {
    r = { service: cleanSubName_(m[1]), status: 'canceling', endDate: parseAnyDate(m[2], ref) };
  } else if ((m = re('([A-Za-z가-힣0-9]+)\\s*(?:플랜|요금제|멤버십)이\\s*DATE에\\s*(?:종료|만료|해지)').exec(t))) {
    r = { service: senderName + ' ' + m[1], status: 'canceling', endDate: parseAnyDate(m[2], ref) };
  } else if ((m = re('(?:subscription|plan|membership)[^.]{0,60}?will\\s+(?:be\\s+)?(?:cancel+ed|end|expire)\\s+on\\s+DATE', 'i').exec(t))) {
    r = { service: senderName, status: 'canceling', endDate: parseAnyDate(m[1], ref) };
  }
  if (r) { r.key = subKey(r.service); return r; }

  // ── Google Play 영수증 ──
  if (/Google Play에서 .+?의 정기 결제/.test(t)) {
    var prod = /상품 가격\s*(.+?)\s*₩\s*([\d,]+)(?:\s*\/\s*(주|월|년))?/.exec(t);
    var app = prod ? (/\(([^)]+)\)\s*$/.exec(prod[1]) || [0, prod[1]])[1] : '';
    r = { service: cleanSubName_(app || (/의 정기 결제/.exec(t) && /Google Play에서 (.+?)의/.exec(t)[1])), status: 'active', currency: 'KRW',
      amount: prod ? toNumber_(prod[2]) : 0, period: prod && prod[3] === '주' ? '주' : '월' };
    if ((m = re('DATE부터 매월 ₩\\s*([\\d,]+)').exec(t))) {
      r.nextDate = parseAnyDate(m[1], ref);
      if (toNumber_(m[2]) !== r.amount) { r.note = '첫 달 ₩' + r.amount.toLocaleString() + ' → 이후 ₩' + toNumber_(m[2]).toLocaleString(); r.amount = toNumber_(m[2]); }
    } else if ((m = re('DATE에\\s*자동으로\\s*갱신').exec(t))) r.nextDate = parseAnyDate(m[1], ref);
    r.key = subKey(r.service);
    return r.service ? r : null;
  }

  // ── 가격 변경 안내 ──
  if ((m = re('([A-Z][A-Za-z0-9+]*(?:\\s[A-Za-z0-9+\\-]+){0,6})\\s*정기\\s*구독[^.]{0,60}?DATE에\\s*요금이\\s*₩\\s*([\\d,]+)에서\\s*₩\\s*([\\d,]+)').exec(t))) {
    return { key: subKey(m[1]), service: cleanSubName_(m[1]), status: 'active', amount: toNumber_(m[4]), currency: 'KRW', nextDate: parseAnyDate(m[2], ref),
      note: parseAnyDate(m[2], ref).getMonth() + 1 + '/' + parseAnyDate(m[2], ref).getDate() + '부터 ₩' + toNumber_(m[3]).toLocaleString() + ' → ₩' + toNumber_(m[4]).toLocaleString() + ' 인상 (동의 안 하면 해지)' };
  }

  // ── 구독 확정 / 다음 결제일 ──
  if ((m = re('다음\\s*(?:청구|결제|갱신)\\s*일(?:은|:|자)?\\s*\\*?\\s*DATE').exec(t)) ||
      (m = re('(?:renews?|renewal date|next (?:billing|payment|charge) date)[^.]{0,30}?DATE', 'i').exec(t))) {
    var plan = /([A-Za-z]+)\s*구독(?:이|을)\s*(?:확정|시작|갱신)/.exec(t);
    return { key: subKey(senderName), service: senderName + (plan ? ' ' + plan[1] : ''), status: 'active', nextDate: parseAnyDate(m[1], ref), period: '월' };
  }

  // ── 유료 플랜 환영 메일 (다음 결제일은 한 달 뒤로 추정) ──
  if ((m = /^(.+?)에 오신 것을 환영/.exec(subj.trim()) || /^Welcome to (.+?)[!.]?$/i.exec(subj.trim())) && /\b(Plus|Pro|Premium|Ultra|Max|Team|Business)\b/.test(m[1])) {
    var nd = new Date(ref.getFullYear(), ref.getMonth() + 1, ref.getDate());
    return { key: subKey(m[1]), service: cleanSubName_(m[1]), status: 'active', nextDate: nd, period: '월', estimated: true };
  }
  return null;
}

if (typeof module !== 'undefined') {
  module.exports = { parseMessage: parseMessage, parseEmail: parseEmail, categorize: categorize, parseSubscription: parseSubscription, parseNotice: parseNotice, unwrapForwardedSms: unwrapForwardedSms,
    parseAnyDate: parseAnyDate, subKey: subKey, DEFAULT_CATEGORY_RULES: DEFAULT_CATEGORY_RULES };
}
