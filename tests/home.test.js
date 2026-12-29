// 실행: node tests/home.test.js  (화면 계산 시험. 자료는 모두 지어낸 것)
const { chromium } = require('playwright'); const path = require('path'); const assert = require('assert');
let n = 0; const T = (d, type, amount, merchant, category, account, o) => Object.assign({ id: 'x' + (++n), date: new Date(d + ':00+09:00').toISOString(), type, amount, merchant, category, account, who: '나', source: '알림', memo: '', raw: '', link: '', counterparty: '', balance: null }, o);
const B = '하나은행 ·00000', txs = [];
['2026-09-30', '2026-10-30', '2026-11-30'].forEach(d => txs.push(T(d + 'T02:30', '수입', 3000000, '회사 급여', '월급', B)));
['2026-10-05', '2026-11-05', '2026-12-05'].forEach(d => txs.push(T(d + 'T12:00', '지출', d === '2026-12-05' ? 20000 : 23000, '배달의민족', '식비', '하나카드(체크)'), T(d + 'T13:00', '지출', 10000, '넷플릭스', '문화/여가', '하나카드(체크)')));
txs.push(T('2026-12-07T12:00', '지출', 40000, '식당', '식비', '삼성카드'), T('2026-12-14T19:00', '지출', 500000, '삼성카드', '카드대금', B), T('2026-12-20T10:00', '지출', 7000, '새 가게', '미분류', '하나카드(체크)'), T('2026-12-21T10:00', '지출', 8000, '새 가게', '미분류', '하나카드(체크)'),
  T('2026-12-10T10:00', '수입', 2000000, '월급', '월급', '현금', { who: '남편', source: '직접입력' }), T('2026-12-10T10:01', '지출', 200000, '용돈', '용돈/기타', '현금', { who: '남편', source: '직접입력' }),
  T('2026-12-10T11:00', '수입', 1700000, '홍길동', '저축/투자', '가나저축은행'), T('2026-12-17T11:00', '수입', 900000, '홍길동', '저축/투자', '가나저축은행'));
const data = { txs, me: '나', partner: '남편', ownNames: ['홍길동'], excludedAccounts: null, viewer: 'me', viewerName: '나', version: '1', cycleStart: 1, budgets: { '전체': 600000 }, aliases: {}, cards: { '삼성카드': { payDay: 14 } },
  accounts: [{ name: '저축통장', match: '가나저축', kind: 'saving' }], balances: {}, notices: [], subs: [], recurStop: {}, privateAccounts: [], categories: ['식비'],
  fixedManual: [{ name: '남편 적금', amount: 100000, day: 5, category: '저축/투자', match: '적금', who: '남편', account: '' }, { name: '월세', amount: 300000, day: 3, category: '주거/공과금', match: '월세', who: '', account: '' }] };
(async () => {
  const b = await chromium.launch(), p = await b.newPage({ viewport: { width: 390, height: 844 }, timezoneId: 'Asia/Seoul' }), errs = [];
  p.on('pageerror', e => errs.push(e.message)); await p.clock.install({ time: new Date('2026-12-28T19:00:00+09:00') });
  await p.addInitScript(d => { window.__PREVIEW__ = d; }, data); await p.goto('file://' + path.join(__dirname, '../apps-script/Index.html')); await p.clock.runFor(2000);
  const r = await p.evaluate(() => { const u = usedOf(S.ym), P = partnerPool(S.ym); return { lab: cycleLabel(S.ym), life: u.life, total: u.total, moved: P.moved, fixed: P.fixed, rec: S.recurring.map(x => x.name), late: lateFixed(S.ym).map(x => x.name), tidy: tidyGroups().map(g => g.list.length) }; });
  assert.strictEqual(r.lab, '11/30~12/29');                    // 남편 월급이 한 달 기준을 흔들지 않음
  assert.strictEqual(r.life, 20000 + 40000 + 15000 + 200000);  // 신용카드 사용 포함, 카드값 출금 제외, 매달 나가는 넷플릭스 제외
  assert.strictEqual(r.total, r.life + 10000);
  assert.deepStrictEqual([r.moved, r.fixed], [1700000, 100000]);   // 남편 월급 200만 - 용돈 20만 - 고정 10만 = 170만까지만 이번 달 저축
  assert(!r.rec.includes('배달의민족') && r.rec.includes('넷플릭스') && !r.rec.includes('삼성카드'));
  assert.deepStrictEqual(r.late, ['월세']); assert.deepStrictEqual(r.tidy, [2]);
  for (const w of ['전체', '나', '남편']) await p.evaluate(x => { S.who = x; S.recurring = detectRecurring(); ['home', 'card', 'acct', 'plan', 'list'].forEach(t => { S.tab = t; render(); }); }, w);
  assert.deepStrictEqual(errs, []); await b.close(); console.log('home ok');
})().catch(e => { console.error(e); process.exit(1); });
