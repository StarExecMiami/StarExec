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
