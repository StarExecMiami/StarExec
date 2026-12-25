const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const repoRoot = path.join(__dirname, '../..');
const treeSource = fs.readFileSync(path.join(repoRoot,
  'starexec-app/src/main/webapp/js/util/tree.js'), 'utf8');
const spaceTreeSource = fs.readFileSync(path.join(repoRoot,
  'starexec-app/src/main/webapp/js/util/spaceTree.js'), 'utf8');
const spacesJspSource = fs.readFileSync(path.join(repoRoot,
  'starexec-app/src/main/webapp/secure/explore/spaces.jsp'), 'utf8');
const spacesJsSource = fs.readFileSync(path.join(repoRoot,
  'starexec-app/src/main/webapp/js/explore/spaces.js'), 'utf8');
const spacePermissionsJspSource = fs.readFileSync(path.join(repoRoot,
  'starexec-app/src/main/webapp/secure/edit/spacePermissions.jsp'), 'utf8');

function runSpaceTree({ chainAttr = '', explicitAttr = undefined, initialSelected = [], existingNodes = ['1', '7', '20', '99', '29883'] }) {
  const handlers = {};
  let capturedSettings = null;
  const selected = [...initialSelected];
  const opened = [];

  const treeInstance = {
    get_node: id => existingNodes.includes(String(id)),
    is_selected: id => selected.includes(String(id)),
    get_selected: () => [...selected],
    deselect_all() { selected.length = 0; },
    select_node(id) { selected.push(String(id)); },
    open_node(id, cb) {
      opened.push(String(id));
      if (cb) cb();
    },
  };

  const $tree = {
    on(event, fn) { handlers[event] = fn; return this; },
    one(event, fn) { handlers[event] = fn; return this; },
    jstree(settings) {
      capturedSettings = settings;
      return settings;
    },
  };

  const $chain = {
    data() { return undefined; },
    attr(name) {
      if (name === 'value') return chainAttr;
      if (name === 'data-explicit-space') return explicitAttr;
      return undefined;
    },
  };

  const $ = selector => (selector === '#spaceChain' ? $chain : $tree);
  const context = { star: {}, $, starexecRoot: '/starexec/', showMessage() {} };
  vm.runInNewContext(treeSource, context);
  vm.runInNewContext(spaceTreeSource, context);

  context.makeSpaceTree('#exploreList', {
    stateKey: 'spaces',
    chain: '#spaceChain',
    select() {},
  });

  const plugins = capturedSettings && capturedSettings.plugins ? Array.from(capturedSettings.plugins) : [];
  const readyEvent = plugins.includes('state') ? 'state_ready.jstree' : 'ready.jstree';
  if (handlers[readyEvent]) {
    handlers[readyEvent]({}, { instance: treeInstance });
  }

  return { capturedSettings, plugins, selected, opened, readyEvent };
}

function loadPersistLastSpaceCookie({ protocol = 'https:', root = '/starexec/' } = {}) {
  const fnMatch = spacesJsSource.match(/function persistLastSpaceCookie\(spaceId\) \{[\s\S]*?\r?\n\}/);
  assert.ok(fnMatch, 'persistLastSpaceCookie function must exist in spaces.js');
  const doc = { cookie: '' };
  const context = {
    starexecRoot: root,
    window: { location: { protocol } },
    document: doc,
  };
  vm.runInNewContext(fnMatch[0], context);
  return { persistLastSpaceCookie: context.persistLastSpaceCookie, doc };
}

test('keeps jsTree state plugin enabled and preserves restored selection on default spaces.jsp visit', () => {
  const { capturedSettings, plugins, selected, opened, readyEvent } = runSpaceTree({
    chainAttr: '',
    explicitAttr: 'false',
    initialSelected: ['29883'],
  });
  assert.deepEqual(plugins, ['state']);
  assert.equal(capturedSettings.state.key, 'starexec-tree-/starexec/spaces');
  assert.equal(readyEvent, 'state_ready.jstree');
  assert.deepEqual(selected, ['29883']);
  assert.deepEqual(opened, []);
});

test('uses cookie chain as fallback when localStorage has no saved selection', () => {
  const { plugins, selected, opened } = runSpaceTree({
    chainAttr: '1,29883',
    explicitAttr: 'false',
    initialSelected: [],
  });
  assert.deepEqual(plugins, ['state']);
  assert.deepEqual(opened, ['1']);
  assert.deepEqual(selected, ['29883']);
});

test('does not let cookie fallback override restored localStorage selection', () => {
  const { plugins, selected, opened } = runSpaceTree({
    chainAttr: '1,20',
    explicitAttr: 'false',
    initialSelected: ['29883'],
  });
  assert.deepEqual(plugins, ['state']);
  assert.deepEqual(opened, []);
  assert.deepEqual(selected, ['29883']);
});

test('honors explicit ?id= deep link even when localStorage has a prior selection, while keeping state plugin active', () => {
  const { plugins, selected, opened } = runSpaceTree({
    chainAttr: '1,7,99',
    explicitAttr: 'true',
    initialSelected: ['20'],
  });
  assert.deepEqual(plugins, ['state']);
  assert.deepEqual(opened, ['1', '7']);
  assert.deepEqual(selected, ['99']);
});

test('falls back to root space 1 when neither localStorage nor cookie provides a space', () => {
  const { plugins, selected } = runSpaceTree({
    chainAttr: '',
    explicitAttr: 'false',
    initialSelected: [],
  });
  assert.deepEqual(plugins, ['state']);
  assert.deepEqual(selected, ['1']);
});

test('spaces.jsp defaults spaceChain to empty and exposes data-explicit-space without HttpOnly blocking JS cookie sync', () => {
  assert.match(spacesJspSource, /String\s+spaceChain\s*=\s*""\s*;/);
  assert.match(spacesJspSource, /data-explicit-space="\$\{explicitSpaceRequest\}"/);
  assert.doesNotMatch(spacesJspSource, /COOKIE_LAST_SPACE_ID[^\n]*HttpOnly/);
});

test('persistLastSpaceCookie writes normalized Path, SameSite=Lax, and conditional Secure flag', () => {
  const httpsEnv = loadPersistLastSpaceCookie({ protocol: 'https:', root: '/starexec/' });
  httpsEnv.persistLastSpaceCookie('29883');
  assert.equal(
    httpsEnv.doc.cookie,
    'starexec_last_space_id=29883; Path=/starexec; Max-Age=31536000; SameSite=Lax; Secure'
  );

  const httpEnv = loadPersistLastSpaceCookie({ protocol: 'http:', root: '/' });
  httpEnv.persistLastSpaceCookie(7);
  assert.equal(
    httpEnv.doc.cookie,
    'starexec_last_space_id=7; Path=/; Max-Age=31536000; SameSite=Lax'
  );

  httpEnv.doc.cookie = '';
  httpEnv.persistLastSpaceCookie('not-a-number');
  assert.equal(httpEnv.doc.cookie, '');
});

test('spacePermissions.jsp?id=1 overrides saved localStorage subspace via data-explicit-space=true', () => {
  assert.match(spacePermissionsJspSource, /request\.setAttribute\("explicitSpaceRequest",\s*true\)/);
  assert.match(spacePermissionsJspSource, /data-explicit-space="\$\{explicitSpaceRequest\}"/);
  const { plugins, selected } = runSpaceTree({
    chainAttr: '1',
    explicitAttr: 'true',
    initialSelected: ['29883'],
  });
  assert.deepEqual(plugins, ['state']);
  assert.deepEqual(selected, ['1']);
});

test('spaces.jsp clears stale/unauthorized numeric cookies and migrates legacy HttpOnly cookies without premature break', () => {
  const cookieLoopMatch = spacesJspSource.match(/for\s*\(Cookie\s+c\s*:\s*cookies\)\s*\{[\s\S]*?break;\s*\}\s*\}/);
  assert.ok(cookieLoopMatch, 'cookie lookup loop must exist in spaces.jsp');
  const loopBody = cookieLoopMatch[0];
  assert.doesNotMatch(
    loopBody,
    /SpaceSecurity\.canUserSeeSpace[\s\S]*?break;\s*\}\s*catch/,
    'must not break out of the cookie loop before running clearCookieHeader on unauthorized numeric space IDs'
  );
  assert.match(loopBody, /migrateCookieHeader/);
  assert.match(loopBody, /clearCookieHeader/);
});
