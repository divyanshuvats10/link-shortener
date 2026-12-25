'use strict';

/* ---------- small helpers ---------- */

const $ = (sel) => document.querySelector(sel);
const SVG_NS = 'http://www.w3.org/2000/svg';
const CODE_RE = /^[0-9A-Za-z]{7}$/;
const SESSION_KEY = 'snip.session';
const nf = new Intl.NumberFormat();

function el(tag, attrs = {}, text) {
  const node = tag.startsWith('svg:') ? document.createElementNS(SVG_NS, tag.slice(4)) : document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) node.setAttribute(k, v);
  if (text !== undefined) node.textContent = text; // textContent only: user URLs are never parsed as HTML
  return node;
}

function showError(target, message) {
  target.textContent = message;
  target.hidden = !message;
}

let toastTimer;
function toast(message) {
  const t = $('#toast');
  t.textContent = message;
  t.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { t.hidden = true; }, 1800);
}

/** Calls the API and turns its JSON error shape into a readable message. */
async function api(path, options = {}) {
  const session = readSession();
  const headers = { 'Content-Type': 'application/json' };
  if (session) headers.Authorization = `Bearer ${session.token}`;
  let res;
  try {
    res = await fetch(path, { headers, ...options });
  } catch {
    throw new Error('Could not reach the server. Is it running?');
  }
  const body = await res.json().catch(() => null);
  if (res.ok) return body;
  if (res.status === 401 && session) {
    signOut('Your session has expired. Sign in again.');
    throw new Error('Your session has expired. Sign in again.');
  }
  if (res.status === 429) throw new Error('Too many requests. Wait a second and try again.');
  const detail = body?.details?.[0];
  if (detail) throw new Error(`${detail.field === 'url' ? 'URL' : detail.field[0].toUpperCase() + detail.field.slice(1)} ${detail.message}.`);
  throw new Error(body?.message || `Request failed (${res.status}).`);
}

function timeAgo(iso) {
  const s = Math.round((Date.now() - new Date(iso).getTime()) / 1000);
  if (s < 60) return 'just now';
  if (s < 3600) return `${Math.floor(s / 60)} min ago`;
  if (s < 86400) return `${Math.floor(s / 3600)} h ago`;
  return new Date(iso).toLocaleDateString();
}

async function copy(text) {
  try {
    await navigator.clipboard.writeText(text);
  } catch {
    const ta = el('textarea');
    ta.value = text;
    document.body.append(ta);
    ta.select();
    document.execCommand('copy');
    ta.remove();
  }
  toast('Copied to clipboard');
}

/* ---------- account ---------- */

/** The signed-in account ({email, token, expiresAt}), or null once the token has expired. */
function readSession() {
  try {
    const session = JSON.parse(localStorage.getItem(SESSION_KEY));
    return session && session.expiresAt > Date.now() ? session : null;
  } catch { return null; }
}

let registering = false;
function setAuthMode(register) {
  registering = register;
  const action = register ? 'Create account' : 'Sign in';
  $('#auth-h').textContent = action;
  $('#auth-btn .btn-label').textContent = action;
  $('#password').autocomplete = register ? 'new-password' : 'current-password';
  $('#auth-switch-text').textContent = register ? 'Already have an account?' : 'New here?';
  $('#auth-switch').textContent = register ? 'Sign in' : 'Create an account';
  showError($('#auth-error'), '');
}

/** Shows the app when signed in, or only the sign-in form when not. */
function renderAccount() {
  const session = readSession();
  $('.tabs').hidden = !session;
  $('#account').hidden = !session;
  $('#account-email').textContent = session?.email ?? '';
  $('#view-auth').hidden = Boolean(session);
  if (session) {
    renderHistory();
    showView('shorten', { updateHash: false });
    route();
  } else {
    $('#view-shorten').hidden = true;
    $('#view-stats').hidden = true;
  }
}

function signOut(message = '') {
  localStorage.removeItem(SESSION_KEY);
  // Leave nothing of this account on screen for the next one
  $('#result').hidden = true;
  $('#stats-body').hidden = true;
  $('#refresh-btn').hidden = true;
  $('#code-input').value = '';
  lastResult = lastStats = currentCode = null;
  setAuthMode(false);
  showError($('#auth-error'), message);
  renderAccount();
}

$('#sign-out').addEventListener('click', () => {
  history.replaceState(null, '', location.pathname);
  signOut();
});
$('#auth-switch').addEventListener('click', () => setAuthMode(!registering));

$('#auth-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  const email = $('#email').value.trim().toLowerCase();
  const password = $('#password').value;
  if (!email || !password) {
    showError($('#auth-error'), 'Enter your email and password.');
    return;
  }
  showError($('#auth-error'), '');
  const btn = $('#auth-btn');
  btn.disabled = true;
  btn.classList.add('loading');
  try {
    const { token, expiresInSeconds } = await api(`/api/auth/${registering ? 'register' : 'login'}`,
      { method: 'POST', body: JSON.stringify({ email, password }) });
    localStorage.setItem(SESSION_KEY, JSON.stringify({ email, token, expiresAt: Date.now() + expiresInSeconds * 1000 }));
    $('#password').value = '';
    renderAccount();
  } catch (err) {
    showError($('#auth-error'), err.message);
  } finally {
    btn.disabled = false;
    btn.classList.remove('loading');
  }
});

/* ---------- tabs + routing (#stats/<code>) ---------- */

function showView(view, { updateHash = true } = {}) {
  for (const tab of document.querySelectorAll('.tab')) {
    const active = tab.dataset.view === view;
    tab.setAttribute('aria-selected', String(active));
    $(`#view-${tab.dataset.view}`).hidden = !active;
  }
  if (updateHash && view === 'shorten') history.replaceState(null, '', location.pathname);
}

for (const tab of document.querySelectorAll('.tab')) {
  tab.addEventListener('click', () => {
    showView(tab.dataset.view);
    if (tab.dataset.view === 'stats') $('#code-input').focus();
    else $('#url').focus();
  });
}

function route() {
  if (!readSession()) return;
  const m = location.hash.match(/^#stats\/([0-9A-Za-z]{7})$/);
  if (m) {
    showView('stats', { updateHash: false });
    $('#code-input').value = m[1];
    loadStats(m[1]);
  }
}
window.addEventListener('hashchange', route);

function openStats(code) {
  if (location.hash === `#stats/${code}`) route();
  else location.hash = `stats/${code}`;
}

/* ---------- history (this browser only, one list per account) ---------- */

const historyKey = () => `snip.links.${readSession()?.email}`;

function readHistory() {
  try { return JSON.parse(localStorage.getItem(historyKey())) || []; } catch { return []; }
}

function saveHistory(items) {
  localStorage.setItem(historyKey(), JSON.stringify(items.slice(0, 20)));
  renderHistory();
}

function renderHistory() {
  const items = readHistory();
  const list = $('#recent-list');
  list.replaceChildren();
  for (const item of items) {
    const li = el('li', { class: 'recent-item' });
    const top = el('div');
    const link = el('a', { class: 'recent-code', href: item.shortUrl, target: '_blank', rel: 'noopener' }, item.shortUrl.replace(/^https?:\/\//, ''));
    top.append(link, el('span', { class: 'recent-when' }, timeAgo(item.createdAt)));
    const target = el('div', { class: 'recent-target', title: item.targetUrl }, item.targetUrl);
    const actions = el('div', { class: 'recent-actions' });
    const copyBtn = el('button', { class: 'btn btn-ghost', type: 'button' }, 'Copy');
    copyBtn.addEventListener('click', () => copy(item.shortUrl));
    const statsBtn = el('button', { class: 'btn btn-ghost', type: 'button' }, 'Stats');
    statsBtn.addEventListener('click', () => openStats(item.code));
    actions.append(copyBtn, statsBtn);
    li.append(top, target, actions);
    list.append(li);
  }
  $('#recent-empty').hidden = items.length > 0;
  $('#clear-history').hidden = items.length === 0;
}

$('#clear-history').addEventListener('click', () => {
  localStorage.removeItem(historyKey());
  renderHistory();
});

/* ---------- shorten ---------- */

let lastResult = null;

$('#shorten-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  const input = $('#url');
  const errorBox = $('#form-error');
  let url = input.value.trim();
  if (!url) {
    input.setAttribute('aria-invalid', 'true');
    showError(errorBox, 'Paste a URL to shorten.');
    return;
  }
  if (!/^https?:\/\//i.test(url)) url = `https://${url}`; // "example.com" → "https://example.com"
  try {
    new URL(url);
  } catch {
    input.setAttribute('aria-invalid', 'true');
    showError(errorBox, 'That doesn’t look like a valid URL.');
    return;
  }

  input.removeAttribute('aria-invalid');
  showError(errorBox, '');
  const btn = $('#shorten-btn');
  btn.disabled = true;
  btn.classList.add('loading');
  try {
    const link = await api('/api/links', { method: 'POST', body: JSON.stringify({ url }) });
    lastResult = link;
    const a = $('#result-link');
    a.href = link.shortUrl;
    a.textContent = link.shortUrl.replace(/^https?:\/\//, '');
    $('#result-target').textContent = link.targetUrl;
    $('#result').hidden = false;
    saveHistory([{ ...link, createdAt: new Date().toISOString() }, ...readHistory().filter((i) => i.code !== link.code)]);
    input.value = '';
    $('#copy-btn').focus();
  } catch (err) {
    showError(errorBox, err.message);
  } finally {
    btn.disabled = false;
    btn.classList.remove('loading');
  }
});

$('#url').addEventListener('input', () => {
  $('#url').removeAttribute('aria-invalid');
  showError($('#form-error'), '');
});
$('#copy-btn').addEventListener('click', () => lastResult && copy(lastResult.shortUrl));
$('#result-stats-btn').addEventListener('click', () => lastResult && openStats(lastResult.code));

/* ---------- analytics ---------- */

let currentCode = null;

function parseCode(raw) {
  const value = raw.trim();
  if (CODE_RE.test(value)) return value;
  try {
    const last = new URL(value.includes('://') ? value : `http://${value}`).pathname.split('/').filter(Boolean).pop();
    if (last && CODE_RE.test(last)) return last;
  } catch { /* fall through */ }
  return null;
}

$('#stats-form').addEventListener('submit', (e) => {
  e.preventDefault();
  const code = parseCode($('#code-input').value);
  if (!code) {
    showError($('#stats-error'), 'Enter a 7-character code (letters and digits) or a short URL.');
    $('#stats-body').hidden = true;
    return;
  }
  openStats(code);
});

$('#refresh-btn').addEventListener('click', () => currentCode && loadStats(currentCode));

async function loadStats(code) {
  currentCode = code;
  showError($('#stats-error'), '');
  $('#refresh-btn').hidden = false;
  try {
    const stats = await api(`/api/links/${encodeURIComponent(code)}/stats`);
    $('#stats-body').hidden = false; // visible first, so charts can measure their width
    renderStats(stats);
  } catch (err) {
    showError($('#stats-error'), err.message);
    $('#stats-body').hidden = true;
  }
}

const HOUR = 3600 * 1000;
const hourLabel = (d) => d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
const dayHourLabel = (d) => d.toLocaleString([], { weekday: 'short', hour: 'numeric', minute: '2-digit' });

function referrerName(ref) {
  if (!ref || ref === 'direct') return 'Direct'; // no Referer header: typed, bookmarked, or from an app
  try { return new URL(ref).hostname.replace(/^www\./, ''); } catch { return ref; }
}

let lastStats = null;
let resizeTimer;
window.addEventListener('resize', () => {
  clearTimeout(resizeTimer);
  resizeTimer = setTimeout(() => { if (lastStats && !$('#stats-body').hidden) renderStats(lastStats); }, 150);
});

/** Charts are drawn at the container's real pixel width, so text stays 11-13px on any screen. */
const chartWidth = (container) => Math.max(280, Math.round(container.clientWidth || 720));

function renderStats(stats) {
  lastStats = stats;
  // 24 hourly buckets ending at the current hour; hours with no clicks are zero
  const end = Math.floor(Date.now() / HOUR) * HOUR;
  const buckets = Array.from({ length: 24 }, (_, i) => ({ t: new Date(end - (23 - i) * HOUR), clicks: 0 }));
  for (const row of stats.byHour) {
    const t = Math.floor(new Date(row.bucket_hour).getTime() / HOUR) * HOUR;
    const b = buckets.find((x) => x.t.getTime() === t);
    if (b) b.clicks += Number(row.clicks);
  }

  // Merge referrers that share a hostname (e.g. different pages on the same site)
  const refMap = new Map();
  for (const r of stats.topReferrers) {
    const name = referrerName(r.referrer);
    refMap.set(name, (refMap.get(name) || 0) + Number(r.clicks));
  }
  const referrers = [...refMap].map(([name, clicks]) => ({ name, clicks })).sort((a, b) => b.clicks - a.clicks);

  const last24 = buckets.reduce((s, b) => s + b.clicks, 0);
  const peak = buckets.reduce((best, b) => (b.clicks > best.clicks ? b : best), { clicks: 0 });
  $('#stat-total').textContent = nf.format(stats.totalClicks);
  $('#stat-24h').textContent = nf.format(last24);
  $('#stat-peak').textContent = peak.clicks ? `${hourLabel(peak.t)} (${nf.format(peak.clicks)})` : '—';
  $('#stat-top-ref').textContent = referrers[0]?.name || '—';
  $('#stat-top-ref').title = referrers[0]?.name || '';

  renderHourlyChart($('#hourly-chart'), buckets);
  renderReferrerChart($('#referrer-chart'), referrers);
  renderTable($('#hourly-table'), ['Hour', 'Clicks'], buckets.slice().reverse().map((b) => [dayHourLabel(b.t), b.clicks]));
  renderTable($('#referrers-table'), ['Source', 'Clicks'], referrers.map((r) => [r.name, r.clicks]));
}

/* ---------- charts (hand-built SVG) ---------- */

/** Axis top for 4 gridlines with a whole-number step (clicks are integers): 4, 8, 20, 40, 100, ... */
function niceMax(value) {
  const raw = Math.max(1, value / 4);
  const pow = 10 ** Math.floor(Math.log10(raw));
  const step = [1, 1.5, 2, 2.5, 3, 4, 5, 6, 8, 10].map((m) => m * pow).find((st) => st >= raw && Number.isInteger(st)) ?? Math.ceil(raw);
  return step * 4;
}

// Column with a 4px rounded top and a square base
function columnPath(x, y, w, h) {
  const r = Math.min(4, h, w / 2);
  return `M${x},${y + h}V${y + r}Q${x},${y} ${x + r},${y}H${x + w - r}Q${x + w},${y} ${x + w},${y + r}V${y + h}Z`;
}

// Horizontal bar with a 4px rounded end and a square base
function barPath(x, y, w, h) {
  const r = Math.min(4, w, h / 2);
  return `M${x},${y}H${x + w - r}Q${x + w},${y} ${x + w},${y + r}V${y + h - r}Q${x + w},${y + h} ${x + w - r},${y + h}H${x}Z`;
}

const tooltip = $('#tooltip');
function attachTooltip(hit, mark, html, placement = 'top') {
  const show = () => {
    const hitBox = hit.getBoundingClientRect();
    const markBox = mark ? mark.getBoundingClientRect() : hitBox;
    tooltip.replaceChildren(...html());
    tooltip.dataset.placement = placement;
    if (placement === 'right') {
      tooltip.hidden = false; // measure before placing
      const width = tooltip.offsetWidth;
      let left = markBox.right + 44; // clear of the value label at the bar's tip
      if (left + width > window.innerWidth - 8) left = markBox.right - width - 8; // no room: inside the bar end
      tooltip.style.left = `${left}px`;
      tooltip.style.top = `${markBox.top + markBox.height / 2}px`;
    } else {
      tooltip.style.left = `${hitBox.left + hitBox.width / 2}px`;
      tooltip.style.top = `${mark ? markBox.top : hitBox.bottom}px`;
    }
    tooltip.hidden = false;
    mark?.classList.add('active');
  };
  const hide = () => { tooltip.hidden = true; mark?.classList.remove('active'); };
  hit.addEventListener('mouseenter', show);
  hit.addEventListener('mouseleave', hide);
  hit.addEventListener('focus', show);
  hit.addEventListener('blur', hide);
}

function tip(title, value) {
  const strong = el('strong', {}, value);
  return [strong, el('br'), document.createTextNode(title)];
}

function renderHourlyChart(container, buckets) {
  container.replaceChildren();
  const W = chartWidth(container), H = W < 480 ? 180 : 220, left = 36, right = 8, top = 18, bottom = 26;
  const plotW = W - left - right, plotH = H - top - bottom;
  const max = niceMax(Math.max(...buckets.map((b) => b.clicks)));
  const svg = el('svg:svg', { viewBox: `0 0 ${W} ${H}`, width: W, height: H, role: 'img', 'aria-label': `Clicks per hour over the last 24 hours, peak ${Math.max(...buckets.map((b) => b.clicks))}` });

  // Gridlines + y ticks
  for (let i = 0; i <= 4; i++) {
    const v = (max / 4) * i;
    const y = top + plotH - (v / max) * plotH;
    svg.append(el('svg:line', { class: i === 0 ? 'baseline' : 'gridline', x1: left, x2: W - right, y1: y, y2: y }));
    svg.append(el('svg:text', { x: left - 8, y: y + 4, 'text-anchor': 'end' }, nf.format(v)));
  }

  const slot = plotW / buckets.length;
  const barW = Math.min(24, slot - 2); // ≤24px, at least a 2px gap
  const peak = Math.max(...buckets.map((b) => b.clicks));
  buckets.forEach((b, i) => {
    const x = left + i * slot + (slot - barW) / 2;
    const h = (b.clicks / max) * plotH;
    const y = top + plotH - h;
    const hit = el('svg:rect', { class: 'hit', x: left + i * slot, y: top, width: slot, height: plotH, tabindex: '0',
      'aria-label': `${dayHourLabel(b.t)}: ${b.clicks} clicks` });
    const bar = h > 0 ? el('svg:path', { class: 'bar', d: columnPath(x, y, barW, h) }) : null;
    svg.append(hit);
    if (bar) svg.append(bar);
    attachTooltip(hit, bar, () => tip(dayHourLabel(b.t), `${nf.format(b.clicks)} click${b.clicks === 1 ? '' : 's'}`));
    // Label only the peak column, plus every 4th hour on the axis
    if (peak > 0 && b.clicks === peak && buckets.findIndex((x2) => x2.clicks === peak) === i) {
      svg.append(el('svg:text', { class: 'value-label', x: x + barW / 2, y: y - 6, 'text-anchor': 'middle' }, nf.format(b.clicks)));
    }
    const every = W < 480 ? 6 : 4; // fewer axis labels on narrow screens
    if ((i % every === every - 1 && i < buckets.length - 2) || i === buckets.length - 1) {
      svg.append(el('svg:text', { x: x + barW / 2, y: H - 8, 'text-anchor': 'middle' }, i === buckets.length - 1 ? 'now' : hourLabel(b.t)));
    }
  });
  container.append(svg);
  if (peak === 0) container.append(el('p', { class: 'chart-empty' }, 'No clicks in the last 24 hours.'));
}

function renderReferrerChart(container, referrers) {
  container.replaceChildren();
  if (referrers.length === 0) {
    container.append(el('p', { class: 'chart-empty' }, 'No clicks yet. Open the short link to record one.'));
    return;
  }
  const rows = referrers.slice(0, 8);
  const W = chartWidth(container), labelW = Math.min(170, Math.round(W * 0.36)), valueW = 56, rowH = 34, barH = 20;
  const maxChars = Math.floor(labelW / 7.5);
  const H = rows.length * rowH;
  const max = Math.max(...rows.map((r) => r.clicks));
  const plotW = W - labelW - valueW;
  const svg = el('svg:svg', { viewBox: `0 0 ${W} ${H}`, width: W, height: H, role: 'img', 'aria-label': `Top sources: ${rows.map((r) => `${r.name} ${r.clicks}`).join(', ')}` });

  rows.forEach((r, i) => {
    const y = i * rowH + (rowH - barH) / 2;
    const w = Math.max(2, (r.clicks / max) * plotW);
    const name = r.name.length > maxChars ? `${r.name.slice(0, maxChars - 1)}…` : r.name;
    svg.append(el('svg:text', { class: 'row-label', x: 0, y: y + barH / 2 + 4 }, name));
    const hit = el('svg:rect', { class: 'hit', x: 0, y: i * rowH, width: W, height: rowH, tabindex: '0', 'aria-label': `${r.name}: ${r.clicks} clicks` });
    const bar = el('svg:path', { class: 'bar', d: barPath(labelW, y, w, barH) });
    svg.append(hit, bar);
    svg.append(el('svg:text', { class: 'value-label', x: labelW + w + 8, y: y + barH / 2 + 4 }, nf.format(r.clicks)));
    attachTooltip(hit, bar, () => tip(r.name, `${nf.format(r.clicks)} click${r.clicks === 1 ? '' : 's'}`), 'right');
  });
  container.append(svg);
}

function renderTable(container, headers, rows) {
  const table = el('table');
  const head = el('tr');
  headers.forEach((h, i) => head.append(el('th', i > 0 ? { class: 'num' } : {}, h)));
  table.append(el('thead'));
  table.tHead.append(head);
  const body = el('tbody');
  for (const row of rows) {
    const tr = el('tr');
    row.forEach((v, i) => tr.append(el('td', i > 0 ? { class: 'num' } : {}, i > 0 ? nf.format(v) : v)));
    body.append(tr);
  }
  table.append(body);
  container.replaceChildren(table);
}

for (const btn of document.querySelectorAll('[data-table-toggle]')) {
  btn.addEventListener('click', () => {
    const table = $(`#${btn.dataset.tableToggle}-table`);
    table.hidden = !table.hidden;
    btn.textContent = table.hidden ? 'Show table' : 'Hide table';
  });
}

/* ---------- start ---------- */

renderAccount();
