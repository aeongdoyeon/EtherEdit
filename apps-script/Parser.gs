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

function cleanMerchant_(s) {
  return String(s || '')
    .replace(/(-?[\d]{1,3}(?:,\d{3})+|-?\d+)\s*원/g, ' ')
    .replace(/(누적|잔액|한도|가용).*$/, ' ')
    .replace(/[가-힣A-Za-z]\*[가-힣A-Za-z]{0,2}(님)?/g, ' ')          // 홍*동 같은 마스킹 이름
    .replace(/\(?(일시불|\d+\s*개월|할부)\)?/g, ' ')
    .replace(/(했어요|했습니다|되었습니다|됐어요|보냈어요|받았어요)/g, ' ')
    .replace(/(승인\s*취소|결제\s*취소|승인|결제|출금|입금|이체|체크|사용|취소|완료|자동이체|국내|해외)/g, ' ')
    .replace(/\(\d{4}\)/g, ' ')
    .replace(/^[\s|:·,\-\/→>]+|[\s|:·,\-\/→>]+$/g, '')
    .replace(/\s+/g, ' ')
    .trim();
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

  var amt = extractAmount_(t);
  if (!amt) return null;

  var type;
  if (CANCEL_WORDS.test(t)) type = '취소';
  else if (INCOME_WORDS.test(t) && !/출금|결제|승인/.test(t)) type = '수입';
  else if (EXPENSE_WORDS.test(t)) type = '지출';
  else if (opts.assumeExpense) type = '지출';
  else return null;

  var dt = extractDateTime_(t, opts.now);
  var account = extractIssuer_(t);

  // 가맹점: ① 날짜/시간 뒤 텍스트 → ② 금액 뒤 텍스트 → ③ 남은 줄 중 마지막 의미있는 줄
  var merchant = '';
  // 앱 푸시 문장형: "스타벅스에서 12,500원 결제했어요", "김철수님에게 30,000원 보냈어요"
  var sent = /([^\n|:]{1,30}?)\s*(?:에서|님?에게|님?께|으로부터|님?으로부터)\s*[\d,]+\s*원/.exec(t);
  if (sent) merchant = cleanMerchant_(sent[1].replace(/^.*(카카오페이|네이버페이|토스|페이코|KB Pay|SOL페이)\s*/, ''));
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
  merchant = merchant.replace(/^\[[^\]]*\]\s*/, '').slice(0, 40) || '(알 수 없음)';

  return { type: type, amount: amt.amount, date: dt.date, merchant: merchant, account: account, raw: raw };
}

/**
 * 메일 1건 파싱: 라벨형("가맹점명: ○○", "결제금액: 12,000원") 우선, 실패 시 문자 파서로.
 */
function parseEmail(subject, body, fromName, opts) {
  opts = opts || {};
  var text = normalizeText_(String(subject || '') + '\n' + String(body || '').slice(0, 6000));
  if (/(광고|newsletter|뉴스레터|이벤트 안내|혜택 안내|unsubscribe)/i.test(subject || '') &&
      !/(승인|결제|영수증|주문|입금|출금)/.test(subject || '')) return null;

  var amountRe = /(?:총\s*결제\s*금액|최종\s*결제\s*금액|결제\s*금액|승인\s*금액|이용\s*금액|거래\s*금액|청구\s*금액|입금\s*금액|출금\s*금액|주문\s*금액|합계)\s*[:：]?\s*(?:KRW\s*)?([\d,]+)\s*원?/;
  var am = amountRe.exec(text);
  if (am && toNumber_(am[1]) > 0) {
    var merchantRe = /(?:이용\s*가맹점|가맹점\s*명|가맹점|상호\s*명|상호|판매자|사용처|받는\s*분|보낸\s*분|입금자)\s*[:：]?\s*([^\n]{1,40})/;
    var mm = merchantRe.exec(text);
    var dt = extractDateTime_(text, opts.now);
    var type = CANCEL_WORDS.test(text) ? '취소' : (/(입금|환급|급여)/.test(subject || '') ? '수입' : '지출');
    var merchant = mm ? cleanMerchant_(mm[1]) : '';
    if (!merchant) merchant = String(fromName || '').replace(/["<>]/g, '').replace(/\s*(고객센터|알림|no-?reply).*$/i, '').trim();
    return {
      type: type, amount: toNumber_(am[1]), date: dt.date,
      merchant: merchant.slice(0, 40) || '(알 수 없음)', account: extractIssuer_(text) || String(fromName || ''),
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
  '자동차': ['주유', '주유소', 'SK에너지', 'GS칼텍스', 'S-OIL', '에쓰오일', '현대오일뱅크', '충전소', '하이패스', '주차', '세차', '자동차보험'],
  '주거/공과금': ['관리비', '전기', '한전', '가스', '도시가스', '수도', '월세', '임대료'],
  '통신': ['SKT', 'SK텔레콤', 'KT', 'LG유플러스', 'LGU+', '알뜰폰', '통신'],
  '구독': ['넷플릭스', 'NETFLIX', '유튜브', 'YouTube', '디즈니', '왓챠', '티빙', '웨이브', '멜론', '지니', '스포티파이', 'Spotify', 'Apple', '애플', 'Google', '구글', 'Claude', 'Anthropic', 'OpenAI', '쿠팡와우', '네이버플러스'],
  '의료/건강': ['병원', '의원', '약국', '치과', '한의원', '내과', '안과', '피부과', '정형외과', '소아과', '헬스', '필라테스', '요가'],
  '생활/쇼핑': ['다이소', '올리브영', '이케아', 'IKEA', '롭스', '세탁', '미용실', '헤어', '네일', '백화점', '아울렛'],
  '문화/여가': ['CGV', '메가박스', '롯데시네마', '영화', '서점', '교보문고', '예스24', '알라딘', '공연', '티켓', '인터파크', '여행', '호텔', '숙박', '야놀자', '여기어때', '에어비앤비', '항공'],
  '교육': ['학원', '교육', '강의', '클래스101', '인프런', '유데미'],
  '경조사/선물': ['축의', '부의', '조의', '선물하기', '꽃', '플라워'],
  '보험/금융': ['보험', '생명', '화재', '이자', '수수료', '대출'],
  '수입': ['급여', '월급', '상여', '이자지급', '환급']
};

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
  if (type === '수입') return '수입';
  var best = null, bestLen = 0;
  for (var cat in DEFAULT_CATEGORY_RULES) {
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

if (typeof module !== 'undefined') {
  module.exports = { parseMessage: parseMessage, parseEmail: parseEmail, categorize: categorize, DEFAULT_CATEGORY_RULES: DEFAULT_CATEGORY_RULES };
}
