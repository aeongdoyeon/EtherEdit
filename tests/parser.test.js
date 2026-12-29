// 실행: node tests/parser.test.js
const assert = require('assert');
const { parseMessage, parseEmail, categorize, parseNotice } = require('../apps-script/Parser.gs');

const now = new Date(2026, 11, 1, 20, 0);
const cases = [
  ['[Web발신]\n신한카드(1234)승인 홍*동 12,500원(일시불)12/01 13:45 스타벅스 강남점 누적1,234,567원',
    { type: '지출', amount: 12500, merchant: '스타벅스 강남점', cat: '카페/간식' }],
  ['[Web발신]\nKB국민카드1234승인\n홍*동님\n38,000원 일시불\n12/01 19:02\n배달의민족\n누적 512,300원',
    { type: '지출', amount: 38000, merchant: '배달의민족', cat: '식비' }],
  ['삼성카드 승인 1234 4,800원 일시불 12/01 08:10 GS25 역삼점',
    { type: '지출', amount: 4800, merchant: 'GS25 역삼점', cat: '편의점' }],
  ['[Web발신]\n현대카드 M 승인\n홍*동\n89,900원 3개월\n11/30 21:33\n쿠팡\n누적1,000,000원',
    { type: '지출', amount: 89900, merchant: '쿠팡', cat: '온라인쇼핑' }],
  ['[Web발신]\n[카카오뱅크] 홍*동(1234) 12/01 09:00 입금 3,200,000원 급여 잔액 4,000,000원',
    { type: '수입', amount: 3200000, merchant: '급여', cat: '월급' }],
  ['[Web발신]\n롯데카드 승인취소 홍*동 12,500원 12/01 14:00 스타벅스',
    { type: '취소', amount: 12500, merchant: '스타벅스' }],
  ['[Web발신]\n하나카드(5678) 승인 김*수 55,000원 일시불 12.01 18:20 GS칼텍스 역삼주유소 누적 300,000원',
    { type: '지출', amount: 55000, cat: '자동차' }],
  ['[신한은행] 12/01 10:11 출금 150,000원 관리비 잔액 2,000,000원',
    { type: '지출', amount: 150000, merchant: '관리비', cat: '주거/공과금' }],
  ['[Web발신]\n삼성3682해외승인 김*연\nKRW 5,940\n12/03 23:59 TRIPOAI', { type: '지출', amount: 5940, merchant: 'TRIPOAI' }],
  ['[Web발신]\n[애큐온저축은행]12월04일00:24\n0021***345**03\n김도연힉스필드\n입금1,463\n잔액41,614,070', { type: '수입', amount: 1463, merchant: '김도연힉스필드' }],
  ['카카오페이\n결제가 완료되었어요.\n\n- 승인번호: 35209267\n- 결제일시: 2026.12.04 11:04\n- 결제금액: 43,980원\n- 결제수단: 하나카드\n- 구매처: 카카오모빌리티\n- 상품명: 택시 운임\n\n*기존에 승인된 요금은 자동 취소되며, 실제 택시 요금만 결제됩니다.',
    { type: '지출', amount: 43980, merchant: '카카오모빌리티' }],
  // 앱 푸시 알림 (안드로이드 알림 수집)
  ['토스 12,500원 결제 | 스타벅스 강남점', { type: '지출', amount: 12500, merchant: '스타벅스 강남점', cat: '카페/간식' }],
  ['카카오페이\n스타벅스에서 12,500원 결제했어요', { type: '지출', amount: 12500, merchant: '스타벅스', cat: '카페/간식' }],
  ['KB Pay 결제 승인 12,500원 스타벅스', { type: '지출', amount: 12500, merchant: '스타벅스' }],
  ['PAYCO\n[결제완료] 쿠팡 27,640원', { type: '지출', amount: 27640, merchant: '쿠팡' }],
  ['PAYCO 결제 완료\n쿠팡(주) 8,200원 결제되었습니다.', { type: '지출', amount: 8200, merchant: '쿠팡' }],
  ['토스뱅크 출금 30,000원 → 이영희', { type: '지출', amount: 30000, merchant: '이영희' }],
  ['[카카오톡] 카카오페이\n결제가 완료되었어요.\n\n- 구매처 : 배스킨라빈스 부천소사점\n- 결제수단 : 삼성카드신용\n- 주문금액 : 41,310원', { type: '지출', amount: 41310, merchant: '배스킨라빈스 부천소사점' }],
  ['[토스] 송금\n최령기님이 보낸 2,000,000원이 내 저축은행 계좌로 입금됐어요.', { type: '수입', amount: 2000000, merchant: '최령기' }],
  ['[토스] 요금납부 출금\n토스뱅크 모임통장에서 삼성카드로 974,909원이 출금됐어요.', { type: '지출', amount: 974909, merchant: '삼성카드', account: '토스뱅크 모임통장' }],
  ['[카카오톡] 토스뱅크\n[토스뱅크 모임통장] \n김*연님, 웨딩통장 모임통장에서 974,909원이 출금됐어요. \n삼성카드 \n12/14 19:43', { type: '지출', amount: 974909, merchant: '삼성카드', account: '토스뱅크 모임통장' }],
  ['카카오뱅크 입금 50,000원 김철수', { type: '수입', amount: 50000, merchant: '김철수' }],
];

let pass = 0;
for (const [text, exp] of cases) {
  const r = parseMessage(text, { now });
  try {
    assert(r, 'parse returned null');
    assert.strictEqual(r.type, exp.type);
    assert.strictEqual(r.amount, exp.amount);
    if (exp.merchant) assert.strictEqual(r.merchant, exp.merchant);
    if (exp.cat) assert.strictEqual(categorize(r.merchant, r.type, []), exp.cat);
    pass++;
  } catch (e) {
    console.error('FAIL:', JSON.stringify(text), '\n  got', r, '\n ', e.message);
  }
}

// 무시해야 하는 문자
assert.strictEqual(parseMessage('[Web발신] 인증번호 [123456]을 입력해주세요', { now }), null); pass++;
assert.strictEqual(parseMessage('(광고) 이번 주 특가 9,900원! 무료수신거부 080', { now }), null); pass++;
assert.strictEqual(parseMessage('[카카오톡] 삼성카드\n[삼성카드]김*연님 12월 결제금액 974,909원 12/14출금완료 \nhttp://q.samsungcard.com/25Oopha', { now }), null); pass++;

// 계좌 확인용 1원은 거래가 아님
assert.strictEqual(parseMessage('[애큐온저축은행]12월04일00:24\n0021***345**03\n토스1234\n입금1\n잔액41,614,070', { now }), null); pass++;
assert.strictEqual(parseMessage('[Web발신]\n하나,12/04 10:20\n123******45607\n입금1원\n본인확인', { now }), null); pass++;

// 메일
const em = parseEmail('[신한카드] 승인 안내', '이용가맹점: 이마트 성수점\n승인금액: 87,650원\n승인일시: 2026.12.01 18:30', '신한카드', { now });
assert.strictEqual(em.amount, 87650); assert.strictEqual(em.merchant, '이마트 성수점');
assert.strictEqual(categorize(em.merchant, em.type, []), '장보기'); pass++;
const em2 = parseEmail('주문하신 상품의 결제가 완료되었습니다', '총 결제금액 32,400원\n배송지 ...', '쿠팡', { now });
assert.strictEqual(em2.amount, 32400); assert.strictEqual(em2.merchant, '쿠팡'); pass++;

// 은행 메일: 계좌·잔액·상대
const bank = parseEmail('[하나은행] 출금 안내', '거래일시: 2026.12.01 09:42\n출금계좌: 336-******-07507\n출금금액: 250,000원\n받는분: 홍길동\n거래후잔액: 1,234,000원', '하나은행', { now });
assert.strictEqual(bank.type, '지출'); assert.strictEqual(bank.amount, 250000);
assert.strictEqual(bank.merchant, '홍길동'); assert.strictEqual(bank.balance, 1234000);
assert.strictEqual(bank.account, '하나은행 ·07507'); pass++;
const bankIn = parseEmail('[하나은행] 입금 안내', '336-******-07507\n입금금액: 3,000,000원\n입금자명: (주)회사급여', '하나은행', { now });
assert.strictEqual(bankIn.type, '수입'); assert.strictEqual(categorize(bankIn.merchant, '수입', []), '월급'); pass++;
assert.strictEqual(categorize('카카오뱅크 적금', '지출', []), '저축/투자'); pass++;

// 학습 규칙이 기본 규칙보다 우선
assert.strictEqual(categorize('쿠팡', '지출', [['쿠팡', '장보기']]), '장보기'); pass++;
assert.strictEqual(categorize('CUBE 카페', '지출', []), '카페/간식'); pass++; // CU 오탐 방지

// 삼성카드 카톡 결제 예정 안내 → 예정(출금일 12/14), 거래 아님
const kb = parseNotice('카카오뱅크 김*연님 (3397) 카드로 이용하신 11월 후불교통 이용대금 71,450원이 12/10 출금될 예정입니다. - 11월 이용대금 : 71,450원 - 출금일 : 12/10', new Date(2026, 11, 8));
assert.strictEqual(kb.name, '카카오뱅크 후불교통'); assert.strictEqual(kb.amount, 71450); assert.strictEqual(kb.dueDate.getDate(), 10); pass++;
const mn = parseNotice('[삼성카드] 12월 명세서가 도착했어요.\n김*연 회원님, 결제금액 안내 드립니다.\n\n■ 결제일\n12월 13일 (12월14일 출금)\n\n■ 결제금액\n974,909원\n\n□ 꼭 확인하세요 \nㆍ결제금액 변경 안내 이후 선결제, 환불 등에 따라 실제 출금액이 달라질 수 있습니다.', new Date(2026, 11, 7));
assert.strictEqual(mn.name, '삼성카드'); assert.strictEqual(mn.amount, 974909); assert.strictEqual(mn.dueDate.getDate(), 14); pass++;
const an = parseMessage('[하나카드] 자동납부 요금 정상승인 안내\n[LG U+ 통신요금 자동] 자동납부 요금 정상승인 안내 85,000원', { now });
assert.strictEqual(an.merchant, 'LG U+ 통신요금'); assert.strictEqual(an.amount, 85000); assert.strictEqual(an.account, '하나카드'); pass++;
const sn = parseNotice('[카카오톡] 삼성카드\n[삼성카드]12/13결제금액 974,909원 (12/14출금,12/04기준) http://q.samsungcard.com/x', new Date(2026, 11, 7));
assert.strictEqual(sn.kind, '카드대금'); assert.strictEqual(sn.name, '삼성카드'); assert.strictEqual(sn.amount, 974909);
assert.strictEqual(sn.dueDate.getMonth(), 11); assert.strictEqual(sn.dueDate.getDate(), 14); pass++;

{ const kb = parseNotice('[메시지] KB국민카드\n[Web발신] [KB국민카드]김*연님 12/22 결제금액 27,890원(연회비 20,000원 포함) (12/11기준)', now);
  assert(kb && kb.kind === '카드대금' && kb.amount === 27890 && kb.name === 'KB국민카드' && kb.dueDate.getDate() === 22); pass++; }
{ const kp = parseNotice('[카카오톡] 카카오페이\n청구서가 도착했어요.\n\n- 청구서명 : 2027년 01월 이용대금명세서\n- 결제금액 : 282,664원\n- 결제일 : 2027.01.04', now);
  assert(kp && kp.amount === 282664 && kp.name === '카카오페이' && kp.dueDate.getFullYear() === 2027 && kp.dueDate.getDate() === 4); pass++; }
const total = cases.length + 18;
console.log(`${pass}/${total} passed`);
process.exit(pass === total ? 0 : 1);
