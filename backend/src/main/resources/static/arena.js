// Shared by every page.
const $ = id => document.getElementById(id);
const esc = s => String(s ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const ART = 'https://art.hearthstonejson.com/v1/256x/';
const artOn = () => localStorage.getItem('bg-art') !== '0';
const MODE = {ranked:'對打', mixed:'混戰', practice:'練習', room:'房間'};
const TRIBE = {BEAST:['野獸','BGS_018'], DEMON:['惡魔','BG35_155'], DRAGON:['龍','BGS_041'], ELEMENTAL:['元素','BGS_121'], MECHANICAL:['機械','BG34_175'],
               MURLOC:['魚人','BG22_403'], PIRATE:['海盜','BG36_344'], QUILBOAR:['野豬人','BG23_017'], UNDEAD:['不死族','BG30_129'], ABERRATION:['畸變怪','BG36_109']};
const FACES = ['BG20_HERO_102','BG20_HERO_283','BG22_HERO_305','BG23_HERO_303','BG24_HERO_100','BG25_HERO_100','BG27_HERO_801','BG31_HERO_811','BG32_HERO_001',
               'BG34_HERO_001','TB_BaconShop_HERO_02','TB_BaconShop_HERO_08',
               'BG20_HERO_242','BG20_HERO_201','BG21_HERO_020','BG22_HERO_201','BG23_HERO_305','BG25_HERO_103','BG26_HERO_104','BG28_HERO_800','BG30_HERO_304','BG32_HERO_002','BG34_HERO_002'];
const artImg = id => artOn() ? `<img src="${ART}${id}.jpg" alt="" loading="lazy" onerror="this.remove()">` : '';

const ROBOT = '<svg viewBox="0 0 44 44" width="62%" fill="none" stroke="#d8cbb6" stroke-width="2.6" stroke-linecap="round" stroke-linejoin="round"><path d="M22 6v6M9 12h26a3 3 0 0 1 3 3v17a3 3 0 0 1-3 3H9a3 3 0 0 1-3-3V15a3 3 0 0 1 3-3zM16 28h12"/><circle cx="16" cy="21" r="1.8"/><circle cx="28" cy="21" r="1.8"/></svg>';
/** A bot's picture: always the same one for the same name. null is the built-in bot. */
function face(name, size) {
  let h = 7; for (const c of name || '') h = (h * 31 + c.charCodeAt(0)) >>> 0;
  return `<span class="face" style="--size:${size}px;--hue:${h % 360}">${name ? `<b>${esc(name.slice(0, 2))}</b>` : ROBOT}${name ? artImg(FACES[h % FACES.length]) : ''}</span>`;
}
const who = (name, size = 28) => `<a class="who" href="/stats.html?bot=${encodeURIComponent(name)}">${face(name, size)}<span>${esc(name)}</span></a>`;
const tribe = (r, size) => `<span class="tribe" style="--size:${size}px" title="${esc((TRIBE[r] || [r])[0])}">${TRIBE[r] ? artImg(TRIBE[r][1]) : ''}</span>`;
/** The types of a game, at most `most` of them; five question marks when they are drawn. */
const tribeRow = (list, size, most = 10) => list.length ? list.slice(0, list.length > most ? most - 1 : most).map(r => tribe(r, size)).join('') +
  (list.length > most ? `<span class="tribe any" style="--size:${size}px;font-size:${size * .42}px">+${list.length - most + 1}</span>` : '') :
  `<span class="tribe any" style="--size:${size}px;font-size:${size * .45}px" title="隨機">?</span>`.repeat(5);

async function api(method, path, body, token) {
  const headers = {}; if (body) headers['Content-Type'] = 'application/json'; if (token) headers['X-Room-Token'] = token;
  const r = await fetch(path, {method, headers, body: body && JSON.stringify(body)});
  const j = await r.json().catch(() => ({}));
  if (!r.ok) { const e = new Error(ERR[j.error] || '伺服器沒有回應，稍後再試。'); e.code = j.error; e.status = r.status; throw e; }
  return j;
}
const get = path => api('GET', path);
const ERR = {closed:'註冊沒有開放，請向主辦者要金鑰。', bad_invite:'邀請碼不對。', bad_name:'名稱要 2 到 20 個字，只能用英文字母、數字、底線和連字號。',
  weak_password:'密碼至少 8 個字。', name_taken:'這個名稱已經有人用了。', bad_login:'名稱或密碼不對。', too_many:'嘗試太多次，請一分鐘後再試。', not_logged_in:'登入已過期，請重新登入。',
  bad_room_name:'房號要 2 到 20 個字，只能用英文字母、數字、底線和連字號。', room_taken:'這個房號已經有人用了，換一個。', too_many_rooms:'房間滿了，晚點再試。',
  bad_settings:'這組設定不能用。', not_owner:'只有房主能操作。', too_many_bots:'對打最多選兩個 bot。', room_busy:'這個房間正在打，打完才能開下一場。', bot_not_here:'選的 bot 已經離開房間了。', no_such_room:'這個房間不存在，可能已經關閉。'};

// The line a player pastes. Windows PowerShell has no &&, and its `curl` is another command than curl.exe.
const wsUrl = (location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/play';
const runLine = (os, args) => `${os === 'windows' ? 'python' : 'python3'} example_bot.py --url ${wsUrl} ${args}`;
const fullLine = (os, args) => (os === 'windows' ? `curl.exe -fsSO ${location.origin}/example_bot.py; ` : `curl -fsSO ${location.origin}/example_bot.py && `) + runLine(os, args);
const thisOs = /Windows/.test(navigator.userAgent) ? 'windows' : 'unix';
const goodName = s => /^[A-Za-z0-9_-]{2,20}$/.test(s);
async function copyText(button, text) {
  const label = button.dataset.label || (button.dataset.label = button.textContent);
  try { await navigator.clipboard.writeText(text); button.textContent = '已複製'; } catch (e) { button.textContent = '請手動選取'; }
  setTimeout(() => button.textContent = label, 1500);
}
const average = a => a.reduce((x, y) => x + y, 0) / a.length;
/** The bots of a game with their average place, best first. */
function sides(g) {
  const by = new Map();
  for (const s of g.seats) if (s.bot) by.set(s.bot, [...(by.get(s.bot) || []), s.placement]);
  return [...by].map(([bot, places]) => ({bot, avg: average(places), seats: places.length})).sort((a, b) => a.avg - b.avg);
}

// Eight seats around a table, coloured by who sits there.
function seatsPic(colors) {
  const at = [[26, 8], [52, 5], [78, 8], [97, 30], [78, 52], [52, 55], [26, 52], [7, 30]];
  return `<svg viewBox="0 0 104 60" aria-hidden="true"><rect x="16" y="14" width="72" height="32" rx="16" fill="#2c5747" stroke="#5b3f28" stroke-width="4"/>${at.map(([x, y], i) => `<circle cx="${x}" cy="${y}" r="5" fill="${colors[i]}"/>`).join('')}</svg>`;
}
const G = '#dca94b', W = '#f0e8dc', X = '#5d5449';
const DUEL_SEATS = [G, W, G, W, G, W, G, W], MIXED_SEATS = [G, W, X, '#8fb7a4', X, X, '#c9785f', X];

// The header: the name on the left always leads home.
const top_ = document.querySelector('.top');
if (top_) top_.insertAdjacentHTML('afterbegin', `<a class="brand" href="/" title="回首頁"><svg viewBox="0 0 30 30" aria-hidden="true"><rect x="1" y="5" width="28" height="20" rx="9" fill="#5b3f28"/><rect x="4" y="8" width="22" height="14" rx="6" fill="#2c5747"/><circle cx="10" cy="15" r="3" fill="#dca94b"/><circle cx="20" cy="15" r="3" fill="#f0e8dc"/></svg>BG Arena</a>
  <nav>${[['/', '大廳'], ['/replay.html', '回放'], ['/stats.html', '統計'], ['/console.html', '自己出牌']].map(([h, t]) => `<a href="${h}"${location.pathname === h || h === '/' && /^\/(index|room)\.html$/.test(location.pathname) ? ' aria-current="page"' : ''}>${t}</a>`).join('')}</nav>`);
