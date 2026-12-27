const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const root = path.resolve(__dirname, '../..');
const jsRoot = path.join(root, 'starexec-app/src/main/webapp/js');

function collectFirstPartyJs(dir) {
  const files = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      if (full !== path.join(jsRoot, 'lib')) {
        files.push(...collectFirstPartyJs(full));
      }
    } else if (entry.name.endsWith('.js')) {
      files.push(full);
    }
  }
  return files;
}

test('all first-party JS files parse cleanly without eval() and legacy packed heatcolor is gone', () => {
  assert.equal(fs.existsSync(path.join(jsRoot, 'lib/jquery.heatcolor.0.0.1.min.js')), false);
  const files = collectFirstPartyJs(jsRoot);
  assert.ok(files.length >= 80, `Expected >= 80 first-party JS files, found ${files.length}`);
  for (const file of files) {
    const src = fs.readFileSync(file, 'utf8');
    assert.doesNotThrow(() => new vm.Script(src, { filename: file }), `Syntax check failed: ${file}`);
    assert.equal(/\beval\s*\(/.test(src), false, `Unexpected eval() in ${file}`);
  }
});

function createHeatcolorJQuery() {
  const src = fs.readFileSync(path.join(jsRoot, 'common/heatcolor.js'), 'utf8');
  const jq = function (arg) {
    if (arg && arg._isWrap) return arg;
    const list = Array.isArray(arg) ? arg : [arg];
    const w = {
      _isWrap: true,
      length: list.length,
      0: list[0],
      val: list[0] ? list[0].val : undefined,
      each(fn) {
        list.forEach((el, i) => fn.call(el, i, el));
        return w;
      },
      css(prop, val) {
        list.forEach((el) => { el.styles[prop] = val; });
        return w;
      },
    };
    w.heatcolor = jq.fn.heatcolor;
    return w;
  };
  jq.fn = {};
  jq.extend = Object.assign;
  vm.runInNewContext(src, { jQuery: jq, Math });
  return jq;
}

test('heatcolor computes valid hex colors, handles reverseOrder, nodeType=3, and equal min/max', () => {
  const jq = createHeatcolorJQuery();
  const els = [
    { nodeType: 1, val: 0, styles: {} },
    { nodeType: 1, val: 50, styles: {} },
    { nodeType: 1, val: 100, styles: {} },
  ];
  jq(els).heatcolor(function () { return this.val; }, {
    minval: 0, maxval: 100, colorStyle: 'greentored', lightness: 0,
  });
  for (const el of els) {
    assert.match(el.styles['background-color'], /^#[0-9a-f]{6}$/);
  }
  assert.notEqual(els[0].styles['background-color'], els[2].styles['background-color']);

  const reversed = [
    { nodeType: 1, val: 0, styles: {} },
    { nodeType: 1, val: 100, styles: {} },
  ];
  jq(reversed).heatcolor(function () { return this.val; }, {
    minval: 0, maxval: 100, colorStyle: 'greentored', reverseOrder: true, lightness: 0,
  });
  assert.equal(reversed[0].styles['background-color'], els[2].styles['background-color']);
  assert.equal(reversed[1].styles['background-color'], els[0].styles['background-color']);

  // Equal min/max should never emit #NaNNaNNaN
  const flatEl = [{ nodeType: 3, val: 50, styles: {} }];
  jq(flatEl).heatcolor(function () { return this.val; }, {
    minval: 50, maxval: 50, colorStyle: 'greentored', lightness: 0,
  });
  assert.match(flatEl[0].styles.color, /^#[0-9a-f]{6}$/);

  // Empty selection should be a safe no-op
  const empty = jq([]);
  assert.equal(empty.heatcolor(() => 0), empty);
});

test('Alerts.hideDismissedStatusBanner removes dismissed notice synchronously and preserves changed text', () => {
  const src = fs.readFileSync(path.join(jsRoot, 'common/alerts.js'), 'utf8');
  const store = new Map();
  let bannerRemoved = false;
  const makeBanner = (msg) => ({
    textContent: msg,
    parentNode: {
      removeChild() { bannerRemoved = true; },
    },
    querySelector(sel) {
      return sel === '.alert__message' ? { textContent: msg } : null;
    },
  });

  let activeBanner = makeBanner('Maintenance at 02:00 UTC.');
  const windowObj = {};
  const ctx = vm.createContext({
    window: windowObj,
    document: {
      getElementById(id) {
        return id === 'system-status-message' ? activeBanner : null;
      },
    },
    sessionStorage: {
      getItem: (k) => (store.has(k) ? store.get(k) : null),
      setItem: (k, v) => store.set(k, String(v)),
      removeItem: (k) => store.delete(k),
    },
    console,
  });
  vm.runInContext(src, ctx);

  const firstKey = windowObj.Alerts.hideDismissedStatusBanner('system-status-message');
  assert.match(firstKey, /^status_notice_-?\d+$/);
  assert.equal(bannerRemoved, false);

  windowObj.Alerts.markDismissed(firstKey);
  const secondKey = windowObj.Alerts.hideDismissedStatusBanner('system-status-message');
  assert.equal(secondKey, null);
  assert.equal(bannerRemoved, true);

  // Changing notice text yields a different key so new notices remain visible
  bannerRemoved = false;
  activeBanner = makeBanner('Different maintenance window.');
  const thirdKey = windowObj.Alerts.hideDismissedStatusBanner('system-status-message');
  assert.ok(thirdKey && thirdKey !== firstKey);
  assert.equal(bannerRemoved, false);
});

test('Alerts.hideDismissedStatusBanner persists in localStorage for 7 days, respects URL changes, and falls back on storage errors', () => {
  const src = fs.readFileSync(path.join(jsRoot, 'common/alerts.js'), 'utf8');
  const localStore = new Map();
  const sessionStore = new Map();
  let bannerRemoved = false;
  let now = 1_700_000_000_000;
  let localThrows = false;

  const makeBanner = (msg, href) => ({
    textContent: msg,
    parentNode: {
      removeChild() { bannerRemoved = true; },
    },
    querySelector(sel) {
      if (sel === '.alert__message') return { textContent: msg };
      if (sel === '.status-message__link') {
        return href ? { getAttribute: (a) => (a === 'href' ? href : null) } : null;
      }
      return null;
    },
  });

  let activeBanner = makeBanner('Scheduled maintenance.', 'https://example.org/jan');
  const windowObj = {};
  const FakeDate = { now: () => now };
  const ctx = vm.createContext({
    window: windowObj,
    Date: FakeDate,
    document: {
      getElementById(id) {
        return id === 'system-status-message' ? activeBanner : null;
      },
    },
    localStorage: {
      getItem: (k) => {
        if (localThrows) throw new Error('SecurityError');
        return localStore.has(k) ? localStore.get(k) : null;
      },
      setItem: (k, v) => {
        if (localThrows) throw new Error('QuotaExceededError');
        localStore.set(k, String(v));
      },
      removeItem: (k) => {
        if (localThrows) throw new Error('SecurityError');
        localStore.delete(k);
      },
    },
    sessionStorage: {
      getItem: (k) => (sessionStore.has(k) ? sessionStore.get(k) : null),
      setItem: (k, v) => sessionStore.set(k, String(v)),
      removeItem: (k) => sessionStore.delete(k),
    },
    console: { warn() {} },
  });
  vm.runInContext(src, ctx);

  const keyJan = windowObj.Alerts.hideDismissedStatusBanner('system-status-message');
  assert.equal(bannerRemoved, false);
  windowObj.Alerts.markDismissedPersistent(keyJan);
  assert.equal(localStore.size, 1);

  // Within 7 days, stays hidden across sessions (even if sessionStorage is empty)
  sessionStore.clear();
  now += 6 * 24 * 60 * 60 * 1000;
  assert.equal(windowObj.Alerts.hideDismissedStatusBanner('system-status-message'), null);
  assert.equal(bannerRemoved, true);

  // Changing URL alone invalidates dismissal immediately
  bannerRemoved = false;
  activeBanner = makeBanner('Scheduled maintenance.', 'https://example.org/feb');
  const keyFeb = windowObj.Alerts.hideDismissedStatusBanner('system-status-message');
  assert.ok(keyFeb && keyFeb !== keyJan);
  assert.equal(bannerRemoved, false);

  // After 7-day TTL expires, original notice reappears and stale key is cleaned up
  bannerRemoved = false;
  activeBanner = makeBanner('Scheduled maintenance.', 'https://example.org/jan');
  now += 2 * 24 * 60 * 60 * 1000;
  assert.equal(windowObj.Alerts.hideDismissedStatusBanner('system-status-message'), keyJan);
  assert.equal(bannerRemoved, false);
  assert.equal(localStore.has('alert_dismissed_' + keyJan), false);

  // When localStorage throws (private mode / quota exceeded), falls back safely to sessionStorage
  localThrows = true;
  windowObj.Alerts.markDismissedPersistent(keyFeb);
  assert.equal(sessionStore.get('alert_dismissed_' + keyFeb), 'true');
  activeBanner = makeBanner('Scheduled maintenance.', 'https://example.org/feb');
  assert.equal(windowObj.Alerts.hideDismissedStatusBanner('system-status-message'), null);
  assert.equal(bannerRemoved, true);
});

test('Alerts.update targets .alert__content BEM element and trash reminder handles TTL, growth, and clear', () => {
  const src = fs.readFileSync(path.join(jsRoot, 'common/alerts.js'), 'utf8');
  const localStore = new Map();
  const sessionStore = new Map();
  let now = 1_700_000_000_000;
  let trashRemoved = false;

  const contentChildren = [];
  const alertContentNode = {
    innerHTML: 'old',
    appendChild(node) { contentChildren.push(node); },
  };
  const updatableAlert = {
    className: 'alert alert--info',
    querySelector(sel) {
      return sel === '.alert__content' ? alertContentNode : null;
    },
  };

  let trashAttrs = { 'data-user-id': '42', 'data-trash-bytes': '1073741824', 'data-trash-items': '500' };
  const trashBanner = {
    getAttribute: (a) => trashAttrs[a] || null,
    parentNode: { removeChild() { trashRemoved = true; } },
  };

  const windowObj = {};
  const ctx = vm.createContext({
    window: windowObj,
    Date: { now: () => now },
    document: {
      getElementById(id) {
        if (id === 'sample-alert') return updatableAlert;
        if (id === 'trash-size-reminder') return trashBanner;
        return null;
      },
      createElement(tag) { return { tag, textContent: '' }; },
      createTextNode(text) { return { text }; },
    },
    localStorage: {
      getItem: (k) => (localStore.has(k) ? localStore.get(k) : null),
      setItem: (k, v) => localStore.set(k, String(v)),
      removeItem: (k) => localStore.delete(k),
    },
    sessionStorage: {
      getItem: (k) => (sessionStore.has(k) ? sessionStore.get(k) : null),
      setItem: (k, v) => sessionStore.set(k, String(v)),
      removeItem: (k) => sessionStore.delete(k),
    },
    console: { warn() {} },
  });
  vm.runInContext(src, ctx);

  // Alerts.update() updates .alert__content cleanly
  windowObj.Alerts.update('sample-alert', { type: 'warning', title: 'Heads up', message: 'Updated text' });
  assert.equal(updatableAlert.className, 'alert alert--warning');
  assert.equal(contentChildren.length, 3);
  assert.equal(contentChildren[0].textContent, 'Heads up');
  assert.equal(contentChildren[2].text, 'Updated text');

  // Trash banner dismisses for 7 days
  windowObj.Alerts.markTrashBannerDismissed('trash-size-reminder');
  assert.equal(windowObj.Alerts.hideDismissedTrashBanner('trash-size-reminder'), null);
  assert.equal(trashRemoved, true);

  // Substantial growth (+50% bytes) resurfaces the reminder early
  trashRemoved = false;
  trashAttrs = { 'data-user-id': '42', 'data-trash-bytes': '2147483648', 'data-trash-items': '510' };
  assert.equal(windowObj.Alerts.hideDismissedTrashBanner('trash-size-reminder'), 'trash_reminder_42');
  assert.equal(trashRemoved, false);

  // Dismissing at 0 bytes (e.g. 500 empty items) then growing to >= 1 GiB resurfaces early
  trashRemoved = false;
  trashAttrs = { 'data-user-id': '42', 'data-trash-bytes': '0', 'data-trash-items': '500' };
  windowObj.Alerts.markTrashBannerDismissed('trash-size-reminder');
  trashAttrs = { 'data-user-id': '42', 'data-trash-bytes': '1073741824', 'data-trash-items': '501' };
  assert.equal(windowObj.Alerts.hideDismissedTrashBanner('trash-size-reminder'), 'trash_reminder_42');
  assert.equal(trashRemoved, false);

  // Dismissing again and calling clearTrashBannerDismissed removes the stored key
  windowObj.Alerts.markTrashBannerDismissed('trash-size-reminder');
  assert.equal(localStore.has('alert_dismissed_trash_reminder_42'), true);
  windowObj.Alerts.clearTrashBannerDismissed('42');
  assert.equal(localStore.has('alert_dismissed_trash_reminder_42'), false);
});

test('format.link adds rel="noopener noreferrer" and delaySpinner reads document.cookie without $.cookie', () => {
  const formatSrc = fs.readFileSync(path.join(jsRoot, 'common/format.js'), 'utf8');
  const linkObj = { target: '', rel: '', href: '', textContent: '', get outerHTML() { return `<a target="${this.target}" rel="${this.rel}" href="${this.href}">${this.textContent}</a>`; } };
  const formatCtx = vm.createContext({
    window: {},
    starexecRoot: '/starexec/',
    document: { createElement: () => linkObj },
  });
  vm.runInContext(formatSrc, formatCtx);
  const html = formatCtx.window.star.format.link('/starexec/secure/details/job.jsp?id=1', 'Job 1');
  assert.match(html, /rel="noopener noreferrer"/);

  const spinnerSrc = fs.readFileSync(path.join(jsRoot, 'common/delaySpinner.js'), 'utf8');
  let cleared = false;
  let readyFn = null;
  let closed = false;
  const dialogEl = { children: () => ({ first: () => ({ text() {} }) }), dialog(cmd) { if (cmd === 'close') closed = true; } };
  function $(arg) {
    if (typeof arg === 'string') return dialogEl;
    return { ready(fn) { readyFn = fn; }, on() {} };
  }
  const spinnerCtx = vm.createContext({
    $,
    document: { cookie: 'other=1; fileDownloadToken=tok%2042; foo=bar' },
    setTimeout,
    setInterval: () => 99,
    clearInterval: () => { cleared = true; },
  });
  spinnerCtx.window = spinnerCtx;
  vm.runInContext(spinnerSrc, spinnerCtx);
  readyFn();
  spinnerCtx.destroyOnReturn('tok 42');
  spinnerCtx.checkCookie();
  assert.equal(cleared, true);
  assert.equal(closed, false); // $dialog not created unless createDialog called
});
