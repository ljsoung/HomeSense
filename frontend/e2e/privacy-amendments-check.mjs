import { chromium } from 'playwright';
import { BASE } from './base.mjs';
const results = [];
function log(name, ok, detail = '') {
  results.push({ name, ok, detail });
  console.log(`${ok ? 'PASS' : 'FAIL'} - ${name}${detail ? ' :: ' + detail : ''}`);
}
const browser = await chromium.launch();
const page = await (await browser.newContext()).newPage();
await page.goto(BASE + '/privacy', { waitUntil: 'networkidle' });
const section = await page.locator('#amendments').innerText();

// 표를 행 단위(셀 배열)로 읽는다 — v1.1이 자기 날짜·비고를 유지하는지 행별로 확인하기 위함.
const rows = await page.locator('#amendments tbody tr').evaluateAll((trs) =>
  trs.map((tr) => [...tr.querySelectorAll('td')].map((td) => td.innerText.trim())),
);
const row = (v) => rows.find((r) => r[0] === v);

// v1.3(2항·8항) 추가 후: 적용일은 v1.3 행을 따르고, 앞선 세 행은 그대로여야 한다. v1.3 내용은
// privacy-token-rotation-check가 본다.
// v1.4(6항) 시행일 확정(2026-12-07) 후: 적용일은 v1.4 행을 따르고, '미정'은 어디에도 없다. v1.3은 자기 날짜를 유지한다.
// v1.5(2항·7항 백업 보관, 2026-12-08) 후: 적용일은 v1.5 행을 따르고 v1.4는 자기 날짜를 유지한다.
log('applies-from date follows the last row (v1.5)', !!row('v1.5') && section.includes(`${row('v1.5')[1]}부터 적용`), row('v1.5')?.[1]);
log('exactly six revision rows: v1.0 ~ v1.5 in order', rows.map((r) => r[0]).join(',') === 'v1.0,v1.1,v1.2,v1.3,v1.4,v1.5', rows.map((r) => r[0]).join(','));
log('v1.5 row date is 2026-12-08', row('v1.5')?.[1] === '2026-12-08', row('v1.5')?.[1]);
log('v1.4 row keeps its own date 2026-12-07', row('v1.4')?.[1] === '2026-12-07', row('v1.4')?.[1]);
log('v1.3 row keeps its own date 2026-09-29', row('v1.3')?.[1] === '2026-09-29', row('v1.3')?.[1]);
log('no 미정 anywhere in amendments', !section.includes('미정'));
log('v1.0 row keeps 2026-09-15 and 최초 제정', row('v1.0')?.[1] === '2026-09-15' && row('v1.0')?.[2] === '최초 제정');
log('v1.1 row keeps its own date 2026-09-21', row('v1.1')?.[1] === '2026-09-21');
log('v1.1 note unchanged (자기 확인 항목 도입 반영)', row('v1.1')?.[2] === '6항 연령 확인 관련 문구 수정: 회원가입 시 만 14세 이상 자기 확인 항목 도입 반영', row('v1.1')?.[2]);
log('v1.2 row keeps its own date 2026-09-21', row('v1.2')?.[1] === '2026-09-21');
log('v1.2 note reads server-side verification', row('v1.2')?.[2] === '6항 연령 확인 관련 문구 수정: 가입 시 서버에서도 연령 확인 항목을 검증하도록 변경 반영', row('v1.2')?.[2]);
log('7-day notice sentence still present', section.includes('최소 7일'));

// 6항(v1.4): 회원정보 수정·이메일 정정 안내 뒤에, 권리 행사를 보호책임자 이메일로 요청하면 지체 없이 조치한다는 문장이 있어야 한다.
const rights = (await page.locator('#rights').innerText()).replace(/\s+/g, ' ');
const editAt = rights.indexOf('마이페이지 > 회원정보 수정에서 닉네임과 비밀번호를 변경할 수 있습니다');
const emailAt = rights.indexOf('정정이 필요한 경우 제10항의 개인정보보호책임자에게 요청할 수 있습니다');
const requestAt = rights.indexOf('위 권리 행사는 “10. 개인정보 보호책임자”에 안내된 이메일로 요청하실 수 있으며, 회사는 본인 확인 후 지체 없이 조치하겠습니다');
log('6항: 회원정보 수정 문장 있음', editAt >= 0);
log('6항: 이메일 정정 문장 있음', emailAt >= 0);
log('6항: 보호책임자 이메일 요청·지체 없이 조치 문장 있음', requestAt >= 0);
log('6항: 순서 = 회원정보 수정 → 이메일 정정 → 보호책임자 요청', editAt >= 0 && editAt < emailAt && emailAt < requestAt, `${editAt},${emailAt},${requestAt}`);
log('6항: "준비 중" 옛 문구 없음', !rights.includes('준비 중'));

// 2항·7항(v1.5): 장애 복구용 일일 백업에 파기·삭제된 정보가 최대 7일 남는다는 고지.
const retention = (await page.locator('#retention').innerText()).replace(/\s+/g, ' ');
const destruction = (await page.locator('#destruction').innerText()).replace(/\s+/g, ' ');
log('2항: 백업 7일 보관 고지', retention.includes('백업은 생성 후 7일이 지나면 자동으로 삭제됩니다') && retention.includes('최대 7일간 남아 있을 수 있습니다'));
log('2항: 백업 복구 시 재삭제 고지', retention.includes('이미 파기된 개인정보를 다시 삭제합니다'));
log('7항: 백업 보관 기간(7일) 문장', destruction.includes('장애 복구용 백업에는 백업 보관 기간(7일) 동안 남아 있다가 자동으로 삭제됩니다'));
await browser.close();
const failed = results.filter((r) => !r.ok);
console.log(`\n${results.length - failed.length}/${results.length} passed`);
process.exit(failed.length > 0 ? 1 : 0);
