'use strict';

const $ = id => document.getElementById(id);

const numFmt = new Intl.NumberFormat('zh-CN');
const compactFmt = new Intl.NumberFormat('zh-CN', { notation: 'compact', maximumFractionDigits: 1 });

const ROLE_LABEL = {
  CUSTOMER: '客户',
  BOT: '机器人',
  HUMAN: '人工'
};

const STATUS_META = {
  DONE: { label: '已完成', dot: 'dot-ok' },
  SENT: { label: '已发送', dot: 'dot-ok' },
  PENDING: { label: '等待回复', dot: 'dot-warn' },
  SENDING: { label: '发送中', dot: 'dot-info' },
  SKIPPED: { label: '未回复', dot: 'dot-muted' },
  RECALLED: { label: '已撤回', dot: 'dot-muted' },
  FAILED: { label: '发送失败', dot: 'dot-bad' },
  CANCELLED: { label: '已取消', dot: 'dot-muted' }
};

const ERROR_TEXT = {
  EXPIRED: '超过可回复时间',
  SEND_LIMIT: '超过发送条数上限',
  RETRY_LIMIT: '多次重试仍失败',
  CONNECTION_CHANGED: '连接中断，不确定是否送达',
  PUSH_UNKNOWN: '不确定是否送达'
};

const MSG_TYPE_TEXT = {
  image: '图片消息',
  voice: '语音消息',
  video: '视频消息',
  file: '文件消息',
  location: '位置消息',
  link: '链接消息',
  miniprogram: '小程序消息',
  merged_msg: '聊天记录'
};

const SVG_TAGS = new Set([
  'svg', 'g', 'defs', 'linearGradient', 'stop', 'path', 'line', 'circle', 'rect', 'text', 'polyline'
]);

// 所有节点均通过安全 DOM API 创建，文本节点绝不按 HTML 解析
function h(tag, props, ...kids) {
  const isSvg = SVG_TAGS.has(tag);
  const el = isSvg
    ? document.createElementNS('http://www.w3.org/2000/svg', tag)
    : document.createElement(tag);
  if (props) {
    for (const [k, v] of Object.entries(props)) {
      if (v === undefined || v === null || v === false) continue;
      if (k.startsWith('on') && typeof v === 'function') {
        el.addEventListener(k.slice(2), v);
      } else if (k === 'className') {
        el.setAttribute('class', v);
      } else {
        el.setAttribute(k, v === true ? '' : String(v));
      }
    }
  }
  const flat = kids.flat(Infinity);
  for (const child of flat) {
    if (child === null || child === undefined || child === false) continue;
    el.append(child instanceof Node ? child : document.createTextNode(String(child)));
  }
  return el;
}

function svgIcon(paths, size = 18, viewBox = '0 0 20 20') {
  return h('svg', {
    viewBox,
    width: size,
    height: size,
    fill: 'none',
    'aria-hidden': 'true'
  }, paths.map(p => h(p.tag || 'path', p.attrs)));
}

const ICONS = {
  users: () => svgIcon([
    { attrs: { d: 'M13.5 16.5V15.2C13.5 13.7 12.3 12.5 10.8 12.5H6.2C4.7 12.5 3.5 13.7 3.5 15.2V16.5', stroke: 'currentColor', 'stroke-width': '1.6', 'stroke-linecap': 'round' } },
    { tag: 'circle', attrs: { cx: '8.5', cy: '7.5', r: '2.8', stroke: 'currentColor', 'stroke-width': '1.6' } },
    { attrs: { d: 'M16.5 16.5V15.3C16.5 14.1 15.7 13.1 14.6 12.7M12.8 4.9C13.9 5.3 14.6 6.3 14.6 7.5C14.6 8.7 13.9 9.7 12.8 10.1', stroke: 'currentColor', 'stroke-width': '1.6', 'stroke-linecap': 'round' } }
  ]),
  message: () => svgIcon([
    { attrs: { d: 'M4 5.5C4 4.12 5.12 3 6.5 3H13.5C14.88 3 16 4.12 16 5.5V11.5C16 12.88 14.88 14 13.5 14H8.6L5.2 16.6C4.74 16.95 4.08 16.62 4.08 16.04V13.6C4.03 13.38 4 13.14 4 12.9V5.5Z', stroke: 'currentColor', 'stroke-width': '1.6', 'stroke-linejoin': 'round' } }
  ]),
  sparkle: () => svgIcon([
    { attrs: { d: 'M10 2.8L11.7 7.6L16.5 9.3L11.7 11L10 15.8L8.3 11L3.5 9.3L8.3 7.6L10 2.8Z', stroke: 'currentColor', 'stroke-width': '1.6', 'stroke-linejoin': 'round' } },
    { attrs: { d: 'M15.3 3.5L15.8 4.8L17.1 5.3L15.8 5.8L15.3 7.1L14.8 5.8L13.5 5.3L14.8 4.8L15.3 3.5Z', fill: 'currentColor' } }
  ]),
  database: () => svgIcon([
    { attrs: { d: 'M4.5 6C4.5 4.62 6.96 3.5 10 3.5C13.04 3.5 15.5 4.62 15.5 6C15.5 7.38 13.04 8.5 10 8.5C6.96 8.5 4.5 7.38 4.5 6Z', stroke: 'currentColor', 'stroke-width': '1.6' } },
    { attrs: { d: 'M4.5 6V14C4.5 15.38 6.96 16.5 10 16.5C13.04 16.5 15.5 15.38 15.5 14V6', stroke: 'currentColor', 'stroke-width': '1.6' } },
    { attrs: { d: 'M4.5 10C4.5 11.38 6.96 12.5 10 12.5C13.04 12.5 15.5 11.38 15.5 10', stroke: 'currentColor', 'stroke-width': '1.6' } }
  ]),
  alert: () => svgIcon([
    { attrs: { d: 'M10 3.5L17 15.8H3L10 3.5Z', stroke: 'currentColor', 'stroke-width': '1.6', 'stroke-linejoin': 'round' } },
    { attrs: { d: 'M10 8V11.2M10 13.6H10.01', stroke: 'currentColor', 'stroke-width': '1.7', 'stroke-linecap': 'round' } }
  ]),
  cpu: () => svgIcon([
    { tag: 'rect', attrs: { x: '6', y: '6', width: '8', height: '8', rx: '1.8', stroke: 'currentColor', 'stroke-width': '1.6' } },
    { attrs: { d: 'M8.5 3.5V6M11.5 3.5V6M8.5 14V16.5M11.5 14V16.5M3.5 8.5H6M3.5 11.5H6M14 8.5H16.5M14 11.5H16.5', stroke: 'currentColor', 'stroke-width': '1.6', 'stroke-linecap': 'round' } }
  ]),
  shieldOk: () => svgIcon([
    { attrs: { d: 'M10 2.5L16.2 5V9.7C16.2 13.5 13.5 16.8 10 17.8C6.5 16.8 3.8 13.5 3.8 9.7V5L10 2.5Z', stroke: 'currentColor', 'stroke-width': '1.6', 'stroke-linejoin': 'round' } },
    { attrs: { d: 'M7.4 10.1L9.2 11.9L12.9 8.2', stroke: 'currentColor', 'stroke-width': '1.7', 'stroke-linecap': 'round', 'stroke-linejoin': 'round' } }
  ], 22),
  arrowRight: () => svgIcon([
    { attrs: { d: 'M4.5 10H15.5M11.5 6L15.5 10L11.5 14', stroke: 'currentColor', 'stroke-width': '1.6', 'stroke-linecap': 'round', 'stroke-linejoin': 'round' } }
  ], 14),
  user: () => svgIcon([
    { tag: 'circle', attrs: { cx: '10', cy: '7.5', r: '3', stroke: 'currentColor', 'stroke-width': '1.6' } },
    { attrs: { d: 'M4.5 16.2C5.2 13.7 7.3 12.2 10 12.2C12.7 12.2 14.8 13.7 15.5 16.2', stroke: 'currentColor', 'stroke-width': '1.6', 'stroke-linecap': 'round' } }
  ], 16),
  group: () => svgIcon([
    { tag: 'circle', attrs: { cx: '7.5', cy: '7.8', r: '2.4', stroke: 'currentColor', 'stroke-width': '1.5' } },
    { tag: 'circle', attrs: { cx: '13.2', cy: '8.3', r: '2', stroke: 'currentColor', 'stroke-width': '1.5' } },
    { attrs: { d: 'M3.5 15.8C4 13.7 5.6 12.5 7.5 12.5C9.4 12.5 11 13.7 11.5 15.8M11.6 12.7C13.5 12.5 15.3 13.6 16 15.6', stroke: 'currentColor', 'stroke-width': '1.5', 'stroke-linecap': 'round' } }
  ], 16),
  bot: () => svgIcon([
    { attrs: { d: 'M10 3.2L11.4 7.1L15.3 8.5L11.4 9.9L10 13.8L8.6 9.9L4.7 8.5L8.6 7.1L10 3.2Z', fill: 'currentColor' } }
  ], 16),
  headset: () => svgIcon([
    { attrs: { d: 'M4.5 11.5V10C4.5 6.96 6.96 4.5 10 4.5C13.04 4.5 15.5 6.96 15.5 10V11.5', stroke: 'currentColor', 'stroke-width': '1.6', 'stroke-linecap': 'round' } },
    { tag: 'rect', attrs: { x: '3.5', y: '10.5', width: '3', height: '4.5', rx: '1.2', stroke: 'currentColor', 'stroke-width': '1.5' } },
    { tag: 'rect', attrs: { x: '13.5', y: '10.5', width: '3', height: '4.5', rx: '1.2', stroke: 'currentColor', 'stroke-width': '1.5' } }
  ], 15),
  book: () => svgIcon([
    { attrs: { d: 'M4.5 4.5C4.5 3.67 5.17 3 6 3H15.5V15.5H6C5.17 15.5 4.5 16.17 4.5 17V4.5Z', stroke: 'currentColor', 'stroke-width': '1.6', 'stroke-linejoin': 'round' } },
    { attrs: { d: 'M8 7H12.5M8 10H11.5', stroke: 'currentColor', 'stroke-width': '1.6', 'stroke-linecap': 'round' } }
  ], 22),
  edit: () => svgIcon([
    { attrs: { d: 'M13.5 3.8L16.2 6.5L7.5 15.2L4.2 15.8L4.8 12.5L13.5 3.8Z', stroke: 'currentColor', 'stroke-width': '1.5', 'stroke-linejoin': 'round' } }
  ], 14),
  check: () => svgIcon([
    { tag: 'circle', attrs: { cx: '10', cy: '10', r: '7.5', stroke: 'currentColor', 'stroke-width': '1.6' } },
    { attrs: { d: 'M6.8 10.2L9 12.4L13.4 7.8', stroke: 'currentColor', 'stroke-width': '1.7', 'stroke-linecap': 'round', 'stroke-linejoin': 'round' } }
  ], 16)
};

function formatTimeFull(ms) {
  if (!ms) return '-';
  const d = new Date(ms);
  const pad = n => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

function formatTimeCompact(ms) {
  if (!ms) return '';
  const now = Date.now();
  const diff = now - ms;
  const d = new Date(ms);
  const pad = n => String(n).padStart(2, '0');
  if (diff >= 0 && diff < 60 * 1000) return '刚刚';
  if (diff >= 0 && diff < 60 * 60 * 1000) return Math.floor(diff / 60000) + ' 分钟前';
  const today = new Date();
  const isToday = d.getFullYear() === today.getFullYear() && d.getMonth() === today.getMonth() && d.getDate() === today.getDate();
  if (isToday) return `${pad(d.getHours())}:${pad(d.getMinutes())}`;
  const yesterday = new Date(today.getTime() - 86400000);
  const isYesterday = d.getFullYear() === yesterday.getFullYear() && d.getMonth() === yesterday.getMonth() && d.getDate() === yesterday.getDate();
  if (isYesterday) return `昨天 ${pad(d.getHours())}:${pad(d.getMinutes())}`;
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

function formatErrorReason(code) {
  if (!code) return '未知错误';
  return ERROR_TEXT[code] || `发送异常（${code}）`;
}

function showError(msg) {
  $('error-text').textContent = msg;
  $('error').hidden = false;
}

function clearError() {
  $('error').hidden = true;
}

let toastTimer = null;
function showToast(msg) {
  const el = $('toast');
  el.replaceChildren(
    h('span', { class: 'toast-icon' }, ICONS.check()),
    h('span', {}, msg)
  );
  el.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { el.hidden = true; }, 2800);
}

$('error-close').addEventListener('click', clearError);

async function api(path, options) {
  let res;
  try {
    res = await fetch('api/' + path, options);
  } catch (_) {
    throw new Error('无法连接到后台服务，请检查网络或服务运行状态后重试');
  }
  if (!res.ok) {
    if (res.status === 400) throw new Error('提交的内容不符合要求，请检查必填项与字数限制后重试');
    if (res.status === 401 || res.status === 403) throw new Error('管理员身份未通过校验，请刷新页面重新登录');
    if (res.status === 404) throw new Error('目标记录不存在或已被更新，请刷新列表后重试');
    throw new Error('接口请求失败（HTTP ' + res.status + '），请稍后再试');
  }
  if (res.status === 204) return null;
  try {
    return await res.json();
  } catch (_) {
    throw new Error('服务返回的数据格式无法解析，请稍后重试');
  }
}

async function run(task) {
  clearError();
  try {
    await task();
  } catch (err) {
    showError(err && err.message ? err.message : '操作未能完成，请稍后重试');
  }
}

function buildEmptyState(iconEl, title, desc, okStyle) {
  return h('div', { class: 'empty-state' },
    h('div', { class: 'empty-icon' + (okStyle ? ' empty-icon-ok' : '') }, iconEl),
    h('p', { class: 'empty-title' }, title),
    desc ? h('p', { class: 'empty-desc' }, desc) : null
  );
}

function buildDataTable(heads, rows) {
  return h('table', { class: 'data-table' },
    h('thead', {}, h('tr', {}, heads.map(col => h('th', { scope: 'col', class: col.cls }, col.name)))),
    h('tbody', {}, rows.map(row => h('tr', {}, row.map((cell, i) => h('td', { class: heads[i].cls }, cell)))))
  );
}

/* ================================================================
   页面一：数据概览
   ================================================================ */
let currentDays = 7;
let statsData = null;

function sumDaily(daily, key) {
  return daily.reduce((acc, item) => acc + (Number(item[key]) || 0), 0);
}

function niceMax(v) {
  if (!Number.isFinite(v) || v <= 4) return 4;
  const p = Math.pow(10, Math.floor(Math.log10(v / 4)));
  const step = [1, 2, 2.5, 5, 10].map(m => m * p).find(s => s * 4 >= v) || p * 10;
  return Math.ceil(step * 4);
}

function renderStatsSkeleton() {
  const cards = [];
  for (let i = 0; i < 6; i++) {
    cards.push(h('div', { class: 'kpi-card' },
      h('div', { class: 'skeleton-box skeleton-w-40' }),
      h('div', { class: 'skeleton-box skeleton-w-55 skeleton-h-lg' }),
      h('div', { class: 'skeleton-box skeleton-w-70' })
    ));
  }
  $('tiles').replaceChildren(...cards);
}

function kpiCard({ label, value, title, icon, iconTone, note, noteTone, extra, valueBad }) {
  return h('article', { class: 'kpi-card' },
    h('div', { class: 'kpi-top' },
      h('span', { class: 'kpi-label' }, label),
      h('span', { class: 'kpi-icon ' + iconTone }, icon)
    ),
    h('div', { class: 'kpi-value' + (valueBad ? ' kpi-value-bad' : ''), title }, value),
    extra,
    note ? h('div', { class: 'kpi-note ' + (noteTone || '') }, note) : null
  );
}

function renderStats() {
  if (!statsData) return;
  const daily = Array.isArray(statsData.daily) ? statsData.daily : [];
  const failures = Array.isArray(statsData.failures) ? statsData.failures : [];
  const customers = Number(statsData.customers) || 0;
  const budget = Number(statsData.tokenBudget) || 0;

  const customerMsgs = sumDaily(daily, 'customer');
  const botReplies = sumDaily(daily, 'reply');
  const queries = sumDaily(daily, 'queries');
  const queryErrors = sumDaily(daily, 'queryErrors');
  const failedCount = sumDaily(daily, 'failed');
  const todayTokens = daily.length ? (Number(daily[daily.length - 1].tokens) || 0) : 0;

  const usageRatio = budget > 0 ? todayTokens / budget : (todayTokens > 0 ? 1 : 0);
  const usagePct = Math.round(usageRatio * 100);
  const fillClass = usageRatio >= 1 ? 'meter-fill over' : (usageRatio >= 0.8 ? 'meter-fill warn' : 'meter-fill');
  const meterFill = h('i', { class: fillClass });
  meterFill.style.width = Math.min(100, Math.max(0, usageRatio * 100)) + '%';

  let tokenNote = budget > 0 ? `每日预算 ${compactFmt.format(budget)} · 已用 ${usagePct}%` : '未配置每日预算上限';
  let tokenTone = '';
  if (budget > 0 && usageRatio >= 1) {
    tokenNote = `已达预算上限（${compactFmt.format(budget)}），今日暂停自动回复`;
    tokenTone = 'kpi-note-bad';
  } else if (budget > 0 && usageRatio >= 0.8) {
    tokenNote = `接近预算上限（${compactFmt.format(budget)} · 已用 ${usagePct}%）`;
    tokenTone = 'kpi-note-warn';
  }

  const replyRateText = customerMsgs > 0
    ? `近 ${currentDays} 天自动回复 · 约 ${Math.min(100, Math.round(botReplies / customerMsgs * 100))}%`
    : `近 ${currentDays} 天机器人自动回复`;

  $('tiles').replaceChildren(
    kpiCard({
      label: '服务客户数',
      value: numFmt.format(customers),
      icon: ICONS.users(),
      iconTone: 'kpi-icon-green',
      note: '累计发起咨询的客户总数'
    }),
    kpiCard({
      label: '客户消息',
      value: numFmt.format(customerMsgs),
      icon: ICONS.message(),
      iconTone: 'kpi-icon-blue',
      note: `近 ${currentDays} 天收到的客户消息`
    }),
    kpiCard({
      label: '机器人回复',
      value: numFmt.format(botReplies),
      icon: ICONS.sparkle(),
      iconTone: 'kpi-icon-green',
      note: replyRateText
    }),
    kpiCard({
      label: '数据查询',
      value: numFmt.format(queries),
      icon: ICONS.database(),
      iconTone: 'kpi-icon-indigo',
      note: queries
        ? (queryErrors > 0 ? `MCP 只读查询 · 失败 ${numFmt.format(queryErrors)} 次` : 'MCP 只读查询 · 全部成功')
        : '周期内暂无只读查询调用',
      noteTone: queryErrors > 0 ? 'kpi-note-warn' : ''
    }),
    kpiCard({
      label: '发送失败',
      value: numFmt.format(failedCount),
      icon: ICONS.alert(),
      iconTone: failedCount > 0 ? 'kpi-icon-red' : 'kpi-icon-green',
      valueBad: failedCount > 0,
      note: failedCount > 0 ? '请查看下方失败记录排查原因' : '全部消息均正常送达',
      noteTone: failedCount > 0 ? 'kpi-note-bad' : 'kpi-note-ok'
    }),
    kpiCard({
      label: '今日 Token',
      value: compactFmt.format(todayTokens),
      title: `精确值：${numFmt.format(todayTokens)} tokens`,
      icon: ICONS.cpu(),
      iconTone: usageRatio >= 1 ? 'kpi-icon-red' : (usageRatio >= 0.8 ? 'kpi-icon-amber' : 'kpi-icon-green'),
      extra: h('div', {
        class: 'meter',
        role: 'progressbar',
        'aria-label': '今日 Token 预算使用进度',
        'aria-valuemin': '0',
        'aria-valuemax': '100',
        'aria-valuenow': String(Math.min(100, usagePct))
      }, meterFill),
      note: tokenNote,
      noteTone: tokenTone
    })
  );

  renderLineChart($('chart-messages'), daily);
  renderBarChart($('chart-tokens'), daily, budget);
  renderFailures(failures);
}

function hideTooltip() {
  $('tip').hidden = true;
}

function positionTooltip(e) {
  const tip = $('tip');
  tip.hidden = false;
  const pad = 12;
  let left = e.clientX + 14;
  let top = e.clientY - tip.offsetHeight - 12;
  if (left + tip.offsetWidth + pad > window.innerWidth) {
    left = Math.max(pad, e.clientX - tip.offsetWidth - 14);
  }
  if (top < pad) {
    top = Math.min(window.innerHeight - tip.offsetHeight - pad, e.clientY + 16);
  }
  tip.style.left = left + 'px';
  tip.style.top = top + 'px';
}

function renderLineChart(container, daily) {
  const wasOpen = Boolean(container.querySelector('details') && container.querySelector('details').open);
  const series = [
    { key: 'customer', name: '客户消息', swatch: 'swatch-s1', lineCls: 'chart-line-s1', dotCls: 'chart-dot-s1', gradId: 'grad-msg-s1', color: '#2563eb' },
    { key: 'reply', name: '机器人回复', swatch: 'swatch-s2', lineCls: 'chart-line-s2', dotCls: 'chart-dot-s2', gradId: 'grad-msg-s2', color: '#07c160' }
  ];

  const header = h('figcaption', { class: 'chart-head' },
    h('span', { class: 'chart-title' }, '每日消息趋势'),
    h('div', { class: 'chart-legend' },
      series.map(s => h('span', { class: 'legend-item' }, h('i', { class: 'legend-swatch ' + s.swatch }), s.name))
    )
  );

  if (!daily.length) {
    container.replaceChildren(header, buildEmptyState(ICONS.message(), '暂无消息趋势数据', '当前统计周期内没有可展示的每日消息记录'));
    return;
  }

  const width = Math.max(300, Math.floor((container.clientWidth || 480) - 40));
  const height = 230;
  const L = 46;
  const R = 14;
  const T = 14;
  const B = 28;
  const plotW = width - L - R;
  const plotH = height - T - B;
  const maxVal = niceMax(Math.max(0, ...daily.flatMap(d => series.map(s => Number(d[s.key]) || 0))));
  const band = plotW / daily.length;
  const xAt = i => daily.length === 1 ? L + plotW / 2 : L + band * (i + 0.5);
  const yAt = v => T + plotH * (1 - v / maxVal);

  const svg = h('svg', {
    class: 'chart-svg',
    viewBox: `0 0 ${width} ${height}`,
    role: 'img',
    'aria-label': '每日消息趋势折线图，详细数据见下方折叠数据表'
  });

  const defs = h('defs', {},
    series.map(s => h('linearGradient', { id: s.gradId, x1: '0', y1: '0', x2: '0', y2: '1' },
      h('stop', { offset: '0%', 'stop-color': s.color, 'stop-opacity': '0.18' }),
      h('stop', { offset: '100%', 'stop-color': s.color, 'stop-opacity': '0.01' })
    ))
  );
  svg.append(defs);

  // Y 轴网格与刻度
  for (let i = 0; i <= 4; i++) {
    const val = (maxVal / 4) * i;
    const py = yAt(val);
    svg.append(
      h('line', { class: i === 0 ? 'chart-axis' : 'chart-grid', x1: L, x2: width - R, y1: py, y2: py }),
      h('text', { x: L - 8, y: py + 4, 'text-anchor': 'end' }, maxVal < 10000 ? numFmt.format(val) : compactFmt.format(val))
    );
  }

  // X 轴刻度
  const maxLabels = Math.max(2, Math.floor(plotW / 54));
  const labelStep = Math.ceil(daily.length / maxLabels);
  daily.forEach((d, i) => {
    if ((daily.length - 1 - i) % labelStep === 0) {
      svg.append(h('text', { x: xAt(i), y: height - 8, 'text-anchor': 'middle' }, String(d.date || '').slice(5).replace('-', '/')));
    }
  });

  // 面积与折线
  const baseline = yAt(0);
  series.forEach(s => {
    const pts = daily.map((d, i) => ({ x: xAt(i), y: yAt(Number(d[s.key]) || 0) }));
    const lineD = pts.map((p, i) => `${i === 0 ? 'M' : 'L'}${p.x.toFixed(1)} ${p.y.toFixed(1)}`).join(' ');
    if (pts.length > 1) {
      const areaD = `${lineD} L${pts[pts.length - 1].x.toFixed(1)} ${baseline.toFixed(1)} L${pts[0].x.toFixed(1)} ${baseline.toFixed(1)} Z`;
      svg.append(h('path', { d: areaD, fill: `url(#${s.gradId})` }));
    }
    svg.append(h('path', { class: s.lineCls, d: lineD }));
  });

  // 悬浮参考线与高亮点
  const cross = h('line', { class: 'chart-cross', y1: T, y2: baseline, visibility: 'hidden' });
  const hoverDots = series.map(s => h('circle', { class: s.dotCls, r: '4.8', visibility: 'hidden' }));
  svg.append(cross, ...hoverDots);

  // 默认标记最后一天节点
  const lastIdx = daily.length - 1;
  series.forEach(s => {
    svg.append(h('circle', {
      class: s.dotCls,
      cx: xAt(lastIdx).toFixed(1),
      cy: yAt(Number(daily[lastIdx][s.key]) || 0).toFixed(1),
      r: '3.8'
    }));
  });

  // 透明交互热区
  const hitArea = h('rect', { x: L, y: T, width: plotW, height: plotH, fill: 'transparent' });
  svg.append(hitArea);

  const clearHover = () => {
    cross.setAttribute('visibility', 'hidden');
    hoverDots.forEach(dot => dot.setAttribute('visibility', 'hidden'));
    hideTooltip();
  };

  svg.addEventListener('pointermove', e => {
    const rect = svg.getBoundingClientRect();
    if (!rect.width) return;
    const relX = (e.clientX - rect.left) * (width / rect.width);
    const idx = Math.max(0, Math.min(daily.length - 1, Math.floor((relX - L) / band)));
    const item = daily[idx];
    const px = xAt(idx);
    cross.setAttribute('x1', px.toFixed(1));
    cross.setAttribute('x2', px.toFixed(1));
    cross.setAttribute('visibility', 'visible');

    series.forEach((s, n) => {
      hoverDots[n].setAttribute('cx', px.toFixed(1));
      hoverDots[n].setAttribute('cy', yAt(Number(item[s.key]) || 0).toFixed(1));
      hoverDots[n].setAttribute('visibility', 'visible');
    });

    const tip = $('tip');
    tip.replaceChildren(
      h('div', { class: 'tip-date' }, item.date),
      ...series.map(s => h('div', { class: 'tip-row' },
        h('span', { class: 'tip-name' }, h('i', { class: 'legend-swatch ' + s.swatch }), s.name),
        h('span', { class: 'tip-val' }, numFmt.format(Number(item[s.key]) || 0))
      ))
    );
    positionTooltip(e);
  });
  svg.addEventListener('pointerleave', clearHover);

  const details = h('details', { class: 'chart-details', open: wasOpen },
    h('summary', {}, '查看明细数据表'),
    h('div', { class: 'table-wrap' },
      buildDataTable(
        [{ name: '日期' }, { name: '客户消息', cls: 'num' }, { name: '机器人回复', cls: 'num' }],
        daily.map(d => [d.date, numFmt.format(Number(d.customer) || 0), numFmt.format(Number(d.reply) || 0)])
      )
    )
  );

  container.replaceChildren(header, h('div', { class: 'chart-svg-wrap' }, svg), details);
}

function renderBarChart(container, daily, budget) {
  const wasOpen = Boolean(container.querySelector('details') && container.querySelector('details').open);

  const header = h('figcaption', { class: 'chart-head' },
    h('span', { class: 'chart-title' }, '每日 Token 用量'),
    h('div', { class: 'chart-legend' },
      h('span', { class: 'legend-item' }, h('i', { class: 'legend-swatch swatch-token' }), '消耗 Token')
    )
  );

  if (!daily.length) {
    container.replaceChildren(header, buildEmptyState(ICONS.cpu(), '暂无 Token 用量记录', '当前统计周期内没有模型消耗数据'));
    return;
  }

  const width = Math.max(300, Math.floor((container.clientWidth || 480) - 40));
  const height = 230;
  const L = 52;
  const R = 14;
  const T = 14;
  const B = 28;
  const plotW = width - L - R;
  const plotH = height - T - B;
  const peak = Math.max(0, ...daily.map(d => Number(d.tokens) || 0));
  const maxVal = niceMax(peak);
  const band = plotW / daily.length;
  const xAt = i => L + band * (i + 0.5);
  const yAt = v => T + plotH * (1 - v / maxVal);
  const baseline = yAt(0);

  const svg = h('svg', {
    class: 'chart-svg',
    viewBox: `0 0 ${width} ${height}`,
    role: 'img',
    'aria-label': '每日 Token 用量柱状图，详细数据见下方折叠数据表'
  });

  svg.append(h('defs', {},
    h('linearGradient', { id: 'grad-token-bar', x1: '0', y1: '0', x2: '0', y2: '1' },
      h('stop', { offset: '0%', 'stop-color': '#07c160' }),
      h('stop', { offset: '100%', 'stop-color': '#0ea5a4' })
    ),
    h('linearGradient', { id: 'grad-token-over', x1: '0', y1: '0', x2: '0', y2: '1' },
      h('stop', { offset: '0%', 'stop-color': '#ef4444' }),
      h('stop', { offset: '100%', 'stop-color': '#f97316' })
    )
  ));

  for (let i = 0; i <= 4; i++) {
    const val = (maxVal / 4) * i;
    const py = yAt(val);
    svg.append(
      h('line', { class: i === 0 ? 'chart-axis' : 'chart-grid', x1: L, x2: width - R, y1: py, y2: py }),
      h('text', { x: L - 8, y: py + 4, 'text-anchor': 'end' }, maxVal < 10000 ? numFmt.format(val) : compactFmt.format(val))
    );
  }

  // 若预算落在坐标轴内，绘制预算参考线
  if (budget > 0 && budget <= maxVal) {
    const by = yAt(budget);
    svg.append(
      h('line', { x1: L, x2: width - R, y1: by, y2: by, stroke: '#d97706', 'stroke-width': '1.2', 'stroke-dasharray': '4 3' }),
      h('text', { x: width - R, y: Math.max(T + 10, by - 4), 'text-anchor': 'end', fill: '#b45309' }, '日预算 ' + compactFmt.format(budget))
    );
  }

  const maxLabels = Math.max(2, Math.floor(plotW / 54));
  const labelStep = Math.ceil(daily.length / maxLabels);
  daily.forEach((d, i) => {
    if ((daily.length - 1 - i) % labelStep === 0) {
      svg.append(h('text', { x: xAt(i), y: height - 8, 'text-anchor': 'middle' }, String(d.date || '').slice(5).replace('-', '/')));
    }
  });

  const barW = Math.min(28, Math.max(4, band * 0.58));
  const bars = [];
  daily.forEach((d, i) => {
    const val = Number(d.tokens) || 0;
    const top = yAt(val);
    const barH = Math.max(0, baseline - top);
    const over = budget > 0 && val >= budget;
    if (barH > 0.5) {
      const r = Math.min(5, barW / 2, barH);
      const cx = xAt(i);
      const pathD = `M${(cx - barW / 2).toFixed(1)} ${baseline.toFixed(1)} V${(top + r).toFixed(1)} q0 ${(-r).toFixed(1)} ${r.toFixed(1)} ${(-r).toFixed(1)} h${(barW - 2 * r).toFixed(1)} q${r.toFixed(1)} 0 ${r.toFixed(1)} ${r.toFixed(1)} V${baseline.toFixed(1)} Z`;
      const bar = h('path', {
        class: 'chart-bar',
        d: pathD,
        fill: over ? 'url(#grad-token-over)' : 'url(#grad-token-bar)'
      });
      bars.push({ idx: i, el: bar });
      svg.append(bar);
    }
  });

  const clearHover = () => {
    bars.forEach(b => b.el.classList.remove('is-dim'));
    hideTooltip();
  };

  svg.addEventListener('pointermove', e => {
    const rect = svg.getBoundingClientRect();
    if (!rect.width) return;
    const relX = (e.clientX - rect.left) * (width / rect.width);
    const idx = Math.max(0, Math.min(daily.length - 1, Math.floor((relX - L) / band)));
    bars.forEach(b => b.el.classList.toggle('is-dim', b.idx !== idx));
    const item = daily[idx];
    const val = Number(item.tokens) || 0;
    const rows = [
      h('div', { class: 'tip-date' }, item.date),
      h('div', { class: 'tip-row' },
        h('span', { class: 'tip-name' }, h('i', { class: 'legend-swatch swatch-token' }), 'Token 用量'),
        h('span', { class: 'tip-val' }, numFmt.format(val))
      )
    ];
    if (budget > 0) {
      rows.push(h('div', { class: 'tip-row' },
        h('span', { class: 'tip-name' }, '预算占比'),
        h('span', { class: 'tip-val' }, Math.round((val / budget) * 100) + '%')
      ));
    }
    $('tip').replaceChildren(...rows);
    positionTooltip(e);
  });
  svg.addEventListener('pointerleave', clearHover);

  const details = h('details', { class: 'chart-details', open: wasOpen },
    h('summary', {}, '查看明细数据表'),
    h('div', { class: 'table-wrap' },
      buildDataTable(
        [{ name: '日期' }, { name: '模型调用', cls: 'num' }, { name: 'Token 用量', cls: 'num' }],
        daily.map(d => [d.date, numFmt.format(Number(d.calls) || 0), numFmt.format(Number(d.tokens) || 0)])
      )
    )
  );

  container.replaceChildren(header, h('div', { class: 'chart-svg-wrap' }, svg), details);
}

function renderFailures(failures) {
  const badge = $('failures-badge');
  badge.textContent = failures.length + ' 条';
  badge.className = 'pill ' + (failures.length > 0 ? 'pill-bad' : 'pill-ok');

  if (!failures.length) {
    $('failures').replaceChildren(
      buildEmptyState(
        ICONS.shieldOk(),
        '这段时间没有发送失败记录',
        '所有机器人回复均已顺利送达企业微信客户端',
        true
      )
    );
    return;
  }

  $('failures').replaceChildren(
    buildDataTable(
      [
        { name: '发生时间', cls: 'nowrap' },
        { name: '会话 ID', cls: 'nowrap' },
        { name: '失败原因' },
        { name: '操作', cls: 'nowrap num' }
      ],
      failures.map(f => [
        h('span', { class: 'mono' }, formatTimeFull(f.time)),
        h('span', { class: 'mono' }, '#' + f.conversationId),
        h('span', { class: 'pill pill-bad', title: f.error || '' }, formatErrorReason(f.error)),
        h('button', {
          type: 'button',
          class: 'btn btn-secondary btn-sm',
          onclick: () => {
            $('search-user').value = '';
            selectedChatId = f.conversationId;
            pendingFailureId = f.messageId;
            location.hash = 'chats';
          }
        }, '定位失败消息', ICONS.arrowRight())
      ])
    )
  );
}

async function loadStats() {
  if (!statsData) renderStatsSkeleton();
  statsData = await api('stats?days=' + currentDays);
  renderStats();
}

document.querySelectorAll('[data-days]').forEach(btn => {
  btn.addEventListener('click', () => {
    const nextDays = Number(btn.dataset.days);
    if (nextDays === currentDays && statsData) return;
    currentDays = nextDays;
    document.querySelectorAll('[data-days]').forEach(b => b.setAttribute('aria-pressed', String(b === btn)));
    run(loadStats);
  });
});

$('stats-refresh').addEventListener('click', () => run(async () => {
  await loadStats();
  showToast('统计数据已刷新');
}));

let resizeTimer = null;
window.addEventListener('resize', () => {
  clearTimeout(resizeTimer);
  resizeTimer = setTimeout(() => {
    if (statsData && !$('page-stats').hidden) renderStats();
  }, 160);
});

/* ================================================================
   页面二：会话记录
   ================================================================ */
let selectedChatId = null;
let pendingFailureId = null;
let chatListCache = [];

function parseConversationUser(rawId) {
  const str = String(rawId || '');
  const groupMatch = /^g:(\d+):/.exec(str);
  if (groupMatch) {
    const member = str.slice(groupMatch[0].length + Number(groupMatch[1]));
    return { isGroup: true, label: '群聊 · ' + (member || str), raw: str };
  }
  const clean = str.replace(/^s:/, '');
  return { isGroup: false, label: clean || str, raw: str };
}

function formatMessagePreview(m) {
  if (m.status === 'RECALLED') return '[已撤回消息]';
  if (m.text) return m.text;
  const label = MSG_TYPE_TEXT[m.type] || '非文字消息';
  return '[' + label + ']';
}

function renderChatListSkeleton() {
  const items = [];
  for (let i = 0; i < 5; i++) {
    items.push(h('div', { class: 'skeleton-card' },
      h('div', { class: 'skeleton-box skeleton-w-55' }),
      h('div', { class: 'skeleton-box skeleton-w-85' }),
      h('div', { class: 'skeleton-box skeleton-w-40' })
    ));
  }
  $('list').replaceChildren(h('div', { class: 'skeleton-stack' }, items));
}

function syncThreadScrollState() {
  const thread = $('thread');
  const main = thread.closest('.chat-main');
  if (main) {
    main.classList.toggle('has-scroll-top', thread.scrollTop > 6);
  }
}

$('thread').addEventListener('scroll', syncThreadScrollState, { passive: true });

function renderThreadSkeleton() {
  $('thread').replaceChildren(
    h('div', { class: 'thread-list' },
      h('div', { class: 'skeleton-bubble is-left' },
        h('div', { class: 'skeleton-box skeleton-w-40' }),
        h('div', { class: 'skeleton-box skeleton-w-85' })
      ),
      h('div', { class: 'skeleton-bubble is-right' },
        h('div', { class: 'skeleton-box skeleton-w-55' }),
        h('div', { class: 'skeleton-box skeleton-w-85' }),
        h('div', { class: 'skeleton-box skeleton-w-70' })
      ),
      h('div', { class: 'skeleton-bubble is-left' },
        h('div', { class: 'skeleton-box skeleton-w-70' })
      )
    )
  );
  $('thread').scrollTop = 0;
  syncThreadScrollState();
}

function renderThreadEmpty() {
  $('thread-header').hidden = true;
  $('thread').replaceChildren(
    buildEmptyState(
      ICONS.message(),
      '选择一个会话查看消息记录',
      '点击左侧任意活跃会话，即可按时间顺序查看客户与机器人交互明细'
    )
  );
  $('thread').scrollTop = 0;
  syncThreadScrollState();
}

function syncSearchResetVisibility() {
  const val = $('search-user').value.trim();
  $('search-reset').hidden = !val;
}

$('search-user').addEventListener('input', syncSearchResetVisibility);

$('search').addEventListener('submit', e => {
  e.preventDefault();
  selectedChatId = null;
  renderThreadEmpty();
  syncSearchResetVisibility();
  run(loadChats);
});

$('search-reset').addEventListener('click', () => {
  $('search-user').value = '';
  syncSearchResetVisibility();
  selectedChatId = null;
  renderThreadEmpty();
  run(loadChats);
});

$('chats-refresh').addEventListener('click', () => run(async () => {
  await loadChats();
  showToast('会话列表已刷新');
}));

async function loadChats() {
  const keyword = $('search-user').value.trim();
  syncSearchResetVisibility();
  renderChatListSkeleton();

  const chats = await api('conversations?user=' + encodeURIComponent(keyword));
  chatListCache = Array.isArray(chats) ? chats : [];

  $('chat-count').textContent = keyword
    ? `精确查找结果：${chatListCache.length} 个会话`
    : `最近活跃会话（共 ${chatListCache.length} 个）`;

  if (!chatListCache.length) {
    $('list').replaceChildren(
      buildEmptyState(
        ICONS.message(),
        keyword ? '未找到匹配的客户会话' : '暂无客户会话记录',
        keyword ? '请确认客户完整 external_userid 大小写是否正确' : '当有客户在企业微信发送消息后，会话会出现在此处'
      )
    );
    if (selectedChatId !== null) {
      await openChat(selectedChatId);
    } else {
      renderThreadEmpty();
    }
    return;
  }

  $('list').replaceChildren(...chatListCache.map(c => {
    const info = parseConversationUser(c.user);
    const statusInfo = STATUS_META[c.status] || { label: c.status || '正常', dot: 'dot-muted' };
    const rolePrefix = ROLE_LABEL[c.role] ? ROLE_LABEL[c.role] + '：' : '';
    const isSelected = selectedChatId === c.id;

    return h('button', {
      type: 'button',
      class: 'chat-item',
      'data-id': c.id,
      'aria-pressed': String(isSelected),
      onclick: () => run(() => openChat(c.id))
    },
      h('span', { class: 'chat-avatar' + (info.isGroup ? ' chat-avatar-group' : ''), 'aria-hidden': 'true' },
        info.isGroup ? ICONS.group() : ICONS.user()
      ),
      h('span', { class: 'chat-item-body' },
        h('span', { class: 'chat-item-top' },
          h('span', { class: 'chat-user', title: info.raw }, info.label),
          h('span', { class: 'chat-time', title: formatTimeFull(c.time) }, formatTimeCompact(c.time))
        ),
        h('span', { class: 'chat-preview' }, rolePrefix + formatMessagePreview(c)),
        h('span', { class: 'chat-item-foot' },
          h('span', { class: 'chat-status' },
            h('span', { class: 'status-dot ' + statusInfo.dot, 'aria-hidden': 'true' }),
            statusInfo.label
          ),
          h('span', { class: 'chat-count-badge' }, numFmt.format(Number(c.count) || 0) + ' 条')
        )
      )
    );
  }));

  if (selectedChatId !== null) {
    await openChat(selectedChatId);
  } else {
    renderThreadEmpty();
  }
}

function renderThreadHeader(id, meta, messages) {
  const userInfo = meta ? parseConversationUser(meta.user) : null;
  const titleText = userInfo ? userInfo.label : ('会话 #' + id);
  const lastMsg = Array.isArray(messages) && messages.length ? messages[messages.length - 1] : null;
  const lastTime = (lastMsg && lastMsg.time) || (meta && meta.time) || 0;
  const msgCount = meta && Number.isFinite(Number(meta.count))
    ? Number(meta.count)
    : (Array.isArray(messages) ? messages.length : null);

  const subParts = [];
  if (userInfo) {
    subParts.push(userInfo.isGroup ? '客户群聊' : '客户单聊');
    subParts.push('会话 #' + id);
  } else {
    subParts.push('历史会话');
  }
  if (lastTime) {
    subParts.push('最近活跃 ' + formatTimeFull(lastTime));
  } else if (!Array.isArray(messages)) {
    subParts.push('正在加载消息记录...');
  }

  const metaPills = [];
  const latestStatus = (lastMsg && lastMsg.status) || (meta && meta.status);
  if (latestStatus === 'FAILED') {
    metaPills.push(h('span', { class: 'pill pill-bad' }, '最近发送失败'));
  }
  if (msgCount !== null) {
    metaPills.push(h('span', { class: 'pill pill-neutral' }, `共 ${numFmt.format(msgCount)} 条消息`));
  }

  $('thread-header').hidden = false;
  $('thread-header').replaceChildren(
    h('div', { class: 'thread-title-group' },
      h('h2', { class: 'thread-title', title: userInfo ? userInfo.raw : titleText }, titleText),
      h('p', { class: 'thread-sub' }, subParts.join(' · '))
    ),
    metaPills.length ? h('div', { class: 'thread-header-meta' }, metaPills) : null
  );
}

function alignThreadToLatest(thread, threadList) {
  threadList.style.paddingBottom = '';
  const viewH = thread.clientHeight;
  if (!viewH || thread.scrollHeight <= viewH + 1) {
    thread.scrollTop = 0;
    syncThreadScrollState();
    return;
  }

  const rows = Array.from(threadList.querySelectorAll('.msg-row'));
  if (!rows.length) {
    thread.scrollTop = thread.scrollHeight;
    syncThreadScrollState();
    return;
  }

  const basePadBottom = parseFloat(getComputedStyle(threadList).paddingBottom) || 24;
  const lastRow = rows[rows.length - 1];
  const bottomEdge = lastRow.offsetTop + lastRow.offsetHeight;

  let firstFitIdx = -1;
  for (let i = rows.length - 1; i >= 0; i--) {
    const topPos = i === 0 ? 0 : (rows[i - 1].offsetTop + rows[i - 1].offsetHeight + 2);
    const needed = (bottomEdge + basePadBottom) - topPos;
    if (needed <= viewH) {
      firstFitIdx = i;
    } else {
      break;
    }
  }

  if (firstFitIdx === 0) {
    thread.scrollTop = 0;
  } else if (firstFitIdx > 0) {
    const prevRow = rows[firstFitIdx - 1];
    const targetTop = prevRow.offsetTop + prevRow.offsetHeight + 2;
    const maxScrollTop = thread.scrollHeight - viewH;
    const extraBottom = Math.max(0, targetTop - maxScrollTop);
    const maxExtra = Math.min(200, Math.floor(viewH * 0.35));
    if (extraBottom <= maxExtra) {
      if (extraBottom > 0) {
        threadList.style.paddingBottom = (basePadBottom + extraBottom) + 'px';
      }
      thread.scrollTop = targetTop;
    } else {
      thread.scrollTop = thread.scrollHeight;
    }
  } else {
    thread.scrollTop = thread.scrollHeight;
  }

  syncThreadScrollState();
}

async function openChat(id) {
  const failureId = pendingFailureId;
  pendingFailureId = null;
  selectedChatId = id;
  document.querySelectorAll('#list .chat-item').forEach(btn => {
    btn.setAttribute('aria-pressed', String(Number(btn.dataset.id) === id));
  });

  const meta = chatListCache.find(c => c.id === id);
  renderThreadHeader(id, meta, null);
  renderThreadSkeleton();

  const messages = await api('conversations/' + encodeURIComponent(id) + '/messages');
  if (selectedChatId !== id) return;

  const list = Array.isArray(messages) ? messages : [];
  renderThreadHeader(id, meta, list);

  if (!list.length) {
    $('thread').replaceChildren(buildEmptyState(ICONS.message(), '该会话暂无消息记录', '可能是空会话或历史消息已清理'));
    $('thread').scrollTop = 0;
    syncThreadScrollState();
    return;
  }

  const nodes = [];
  if (list.length >= 200) {
    nodes.push(h('div', { class: 'thread-notice' }, '仅展示最近 200 条历史消息'));
  }

  let target;
  list.forEach(m => {
    const isCustomer = m.role === 'CUSTOMER';
    const isHuman = m.role === 'HUMAN';
    const isFailed = m.status === 'FAILED' || Boolean(m.error);

    let rowCls = 'msg-row';
    if (!isCustomer) rowCls += ' is-out';
    if (!isCustomer && !isHuman) rowCls += ' is-bot';
    if (isHuman) rowCls += ' is-human';
    if (isFailed) rowCls += ' is-failed';

    const avatarCls = isCustomer ? 'msg-avatar avatar-customer' : (isHuman ? 'msg-avatar avatar-human' : 'msg-avatar avatar-bot');
    const avatarIcon = isCustomer ? ICONS.user() : (isHuman ? ICONS.headset() : ICONS.bot());
    const statusInfo = STATUS_META[m.status];
    const showStatusPill = statusInfo && m.status !== 'DONE' && m.status !== 'SENT';

    const metaChildren = [
      h('span', { class: 'msg-role' }, ROLE_LABEL[m.role] || m.role || '未知'),
      h('span', {}, formatTimeFull(m.time))
    ];
    if (showStatusPill && !isFailed) {
      metaChildren.push(h('span', { class: 'pill pill-neutral' }, statusInfo.label));
    }

    const isNonText = !m.text || m.status === 'RECALLED';
    const bubbleInner = isNonText
      ? h('span', { class: 'msg-type-tag' }, formatMessagePreview(m))
      : m.text;

    const contentChildren = [
      h('div', { class: 'msg-meta' }, metaChildren),
      h('div', { class: 'msg-bubble' }, bubbleInner)
    ];

    if (isFailed) {
      const reason = m.error ? formatErrorReason(m.error) : '消息发送失败';
      contentChildren.push(
        h('div', { class: 'msg-error-tag' },
          ICONS.alert(),
          h('span', {}, '发送失败 · ' + reason)
        )
      );
    }

    const row = h('article', { class: rowCls },
      h('span', { class: avatarCls, 'aria-hidden': 'true' }, avatarIcon),
      h('div', { class: 'msg-content' }, contentChildren)
    );
    if (failureId && m.messageId === failureId) target = row;
    nodes.push(row);
  });

  const thread = $('thread');
  const threadList = h('div', { class: 'thread-list' }, nodes);
  thread.replaceChildren(threadList);
  if (target) {
    target.tabIndex = -1;
    target.focus({ preventScroll: true });
    target.scrollIntoView({ block: 'center' });
  } else {
    alignThreadToLatest(thread, threadList);
    if (failureId) showError('当前会话最近 200 条消息中未找到该记录。');
  }
}

/* ================================================================
   页面三：知识库 FAQ
   ================================================================ */
let editingFaqId = null;
let faqsCache = [];
let faqFilter = 'all';
const expandedFaqIds = new Set();

function updateCharCounts() {
  const qLen = $('faq-question').value.length;
  const aLen = $('faq-answer').value.length;
  $('faq-q-count').textContent = `${qLen} / 500`;
  $('faq-a-count').textContent = `${aLen} / 5000`;
}

$('faq-question').addEventListener('input', updateCharCounts);
$('faq-answer').addEventListener('input', updateCharCounts);

function setFaqForm(faq) {
  editingFaqId = faq ? faq.id : null;
  $('faq-question').value = faq ? (faq.question || '') : '';
  $('faq-answer').value = faq ? (faq.answer || '') : '';
  $('faq-enabled').checked = faq ? Boolean(faq.enabled) : true;
  $('faq-title').textContent = faq ? '编辑问答' : '新增问答';
  $('faq-mode-badge').hidden = !faq;
  $('faq-cancel').hidden = !faq;
  $('faq-submit').textContent = faq ? '保存修改' : '保存问答';
  updateCharCounts();
  renderFaqList();
  if (faq) {
    $('faq').scrollIntoView({ behavior: 'smooth', block: 'nearest' });
    $('faq-question').focus();
  }
}

async function saveFaqRequest(id, payload) {
  await api('faqs' + (id ? '/' + encodeURIComponent(id) : ''), {
    method: id ? 'PUT' : 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload)
  });
}

function renderFaqSkeleton() {
  const items = [];
  for (let i = 0; i < 3; i++) {
    items.push(h('div', { class: 'skeleton-card' },
      h('div', { class: 'skeleton-box skeleton-w-55' }),
      h('div', { class: 'skeleton-box skeleton-w-85' }),
      h('div', { class: 'skeleton-box skeleton-w-70' })
    ));
  }
  $('faq-list').replaceChildren(h('div', { class: 'skeleton-stack' }, items));
}

function renderFaqList() {
  const total = faqsCache.length;
  const enabledCount = faqsCache.filter(f => Boolean(f.enabled)).length;
  $('faq-summary').textContent = `共 ${total} 条问答 · 已启用 ${enabledCount} 条`;

  const visible = faqsCache.filter(f => {
    if (faqFilter === 'enabled') return Boolean(f.enabled);
    if (faqFilter === 'disabled') return !f.enabled;
    return true;
  });

  if (!visible.length) {
    const emptyTitle = total === 0 ? '知识库还没有问答条目' : '当前筛选条件下暂无问答';
    const emptyDesc = total === 0
      ? '在左侧填写高频业务问题与标准答案，启用后机器人将优先使用它们回复客户'
      : '切换上方筛选条件即可查看其他状态的问答条目';
    $('faq-list').replaceChildren(buildEmptyState(ICONS.book(), emptyTitle, emptyDesc));
    return;
  }

  $('faq-list').replaceChildren(...visible.map(f => {
    const isEnabled = Boolean(f.enabled);
    const answerText = String(f.answer || '');
    const isLong = answerText.length > 110 || (answerText.match(/\n/g) || []).length >= 3;
    const isExpanded = expandedFaqIds.has(f.id);

    const toggleExpandBtn = isLong
      ? h('button', {
        type: 'button',
        class: 'btn-link',
        onclick: () => {
          if (expandedFaqIds.has(f.id)) expandedFaqIds.delete(f.id);
          else expandedFaqIds.add(f.id);
          renderFaqList();
        }
      }, isExpanded ? '收起全文' : '展开全文')
      : null;

    return h('article', { class: 'faq-item' + (editingFaqId === f.id ? ' is-editing' : '') },
      h('div', { class: 'faq-item-top' },
        h('h3', { class: 'faq-question' }, f.question),
        h('span', { class: 'pill ' + (isEnabled ? 'pill-ok' : 'pill-neutral') },
          h('span', { class: 'status-dot ' + (isEnabled ? 'dot-ok' : 'dot-muted'), 'aria-hidden': 'true' }),
          isEnabled ? '已启用' : '已停用'
        )
      ),
      h('p', { class: 'faq-answer' + (isLong && !isExpanded ? ' is-clamped' : '') }, answerText),
      h('div', { class: 'faq-item-foot' },
        toggleExpandBtn,
        h('div', { class: 'faq-item-actions' },
          h('button', {
            type: 'button',
            class: 'btn btn-secondary btn-sm',
            'aria-label': '编辑：' + f.question,
            onclick: () => setFaqForm(f)
          }, ICONS.edit(), '编辑'),
          h('button', {
            type: 'button',
            class: 'btn btn-secondary btn-sm',
            'aria-label': (isEnabled ? '停用：' : '启用：') + f.question,
            onclick: () => run(async () => {
              await saveFaqRequest(f.id, {
                question: f.question,
                answer: f.answer,
                enabled: !isEnabled
              });
              showToast(isEnabled ? '已停用该问答' : '已启用该问答');
              await loadFaqs();
            })
          }, isEnabled ? '停用' : '启用')
        )
      )
    );
  }));
}

async function loadFaqs() {
  if (!faqsCache.length) renderFaqSkeleton();
  const data = await api('faqs');
  faqsCache = Array.isArray(data) ? data : [];
  renderFaqList();
}

document.querySelectorAll('[data-faq-filter]').forEach(btn => {
  btn.addEventListener('click', () => {
    faqFilter = btn.dataset.faqFilter;
    document.querySelectorAll('[data-faq-filter]').forEach(b => b.setAttribute('aria-pressed', String(b === btn)));
    renderFaqList();
  });
});

$('faq').addEventListener('submit', e => {
  e.preventDefault();
  const question = $('faq-question').value.trim();
  const answer = $('faq-answer').value.trim();
  const enabled = $('faq-enabled').checked;

  if (!question) {
    showError('请填写问题标题（最多 500 字）');
    $('faq-question').focus();
    return;
  }
  if (!answer) {
    showError('请填写标准答案（最多 5000 字）');
    $('faq-answer').focus();
    return;
  }

  const submitBtn = $('faq-submit');
  const isEdit = editingFaqId !== null;
  run(async () => {
    submitBtn.disabled = true;
    try {
      await saveFaqRequest(editingFaqId, { question, answer, enabled });
      setFaqForm(null);
      showToast(isEdit ? '问答修改已保存' : '已新增知识库问答');
      await loadFaqs();
    } finally {
      submitBtn.disabled = false;
    }
  });
});

$('faq-cancel').addEventListener('click', () => setFaqForm(null));

/* ================================================================
   Hash 路由
   ================================================================ */
const PAGES = {
  stats: loadStats,
  chats: loadChats,
  faqs: loadFaqs
};

function navigate() {
  hideTooltip();
  const key = location.hash.replace(/^#/, '');
  const active = Object.prototype.hasOwnProperty.call(PAGES, key) ? key : 'stats';

  for (const page of Object.keys(PAGES)) {
    $('page-' + page).hidden = page !== active;
  }

  document.querySelectorAll('.nav-item').forEach(link => {
    if (link.dataset.nav === active) {
      link.setAttribute('aria-current', 'page');
    } else {
      link.removeAttribute('aria-current');
    }
  });

  run(PAGES[active]);
}

window.addEventListener('hashchange', navigate);
updateCharCounts();
navigate();
