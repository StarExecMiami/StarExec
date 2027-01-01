const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const REPO_ROOT = path.resolve(__dirname, '..', '..');
const SHARED_JS = fs.readFileSync(
  path.join(REPO_ROOT, 'starexec-app/src/main/webapp/js/shared/sharedFunctions.js'),
  'utf8'
);
const SPACE_PERMISSIONS_JS = fs.readFileSync(
  path.join(REPO_ROOT, 'starexec-app/src/main/webapp/js/edit/spacePermissions.js'),
  'utf8'
);
const ADMIN_PERMISSIONS_JS = fs.readFileSync(
  path.join(REPO_ROOT, 'starexec-app/src/main/webapp/js/admin/permissions.js'),
  'utf8'
);

function createHarness(scripts, { locationHref } = {}) {
  const elements = new Map();
  const gets = [];
  const posts = [];
  const messages = [];
  let readyFn = null;
  let mountArgs = null;

  const makeEl = (selector) => {
    if (!elements.has(selector)) {
      const listeners = {};
      const attrs = {};
      const self = {
        selector,
        length: 1,
        listeners,
        attrs,
        hidden: false,
        disabled: false,
        checked: false,
        dialogOptions: null,
        ready(fn) {
          readyFn = fn;
          return self;
        },
        hide() { this.hidden = true; return this; },
        show() { this.hidden = false; return this; },
        prop(k, v) {
          if (arguments.length === 1) return this[k];
          this[k] = v;
          return this;
        },
        attr(k, v) {
          if (arguments.length === 1) return attrs[k];
          attrs[k] = v;
          return this;
        },
        text(v) {
          if (arguments.length === 0) return attrs.text;
          attrs.text = v;
          return this;
        },
        val(v) {
          if (arguments.length === 0) return attrs.value;
          attrs.value = v;
          return this;
        },
        is(sel) {
          if (sel === ':checked') return this.checked;
          return false;
        },
        on(evt, selOrFn, maybeFn) {
          const fn = typeof selOrFn === 'function' ? selOrFn : maybeFn;
          listeners[evt] = fn;
          return this;
        },
        off(evt) {
          if (evt) {
            delete listeners[evt];
          } else {
            Object.keys(listeners).forEach((key) => delete listeners[key]);
          }
          return this;
        },
        click(fn) {
          if (typeof fn === 'function') {
            listeners.click = fn;
          } else if (listeners.click) {
            listeners.click.call(this, { preventDefault() {} });
          }
          return this;
        },
        button() { return this; },
        dialog(arg) {
          if (arg && typeof arg === 'object') {
            this.dialogOptions = arg;
          }
          return this;
        },
        hasClass() { return false; },
        find() { return makeEl(`${selector}:find`); },
        empty() { return this; },
        append() { return this; },
        prependTo() { return this; },
        detach() { return this; },
        addClass() { return this; },
        removeClass() { return this; },
        fadeIn() { return this; },
        fadeOut() { return this; },
      };
      elements.set(selector, self);
    }
    return elements.get(selector);
  };

  const $ = (sel) => {
    if (typeof sel === 'function') {
      readyFn = sel;
      return undefined;
    }
    return makeEl(sel && typeof sel === 'object' ? String(sel) : String(sel));
  };
  $.get = (url, callback, dataType) => {
    const request = {
      url,
      callback,
      dataType,
      failCb: null,
      fail(fn) { this.failCb = fn; return this; },
    };
    gets.push(request);
    return request;
  };
  $.inArray = (value, array) => array.indexOf(value);
  $.post = (url, data, callback, dataType) => {
    const request = {
      url,
      data,
      callback,
      dataType,
      failCb: null,
      fail(fn) { this.failCb = fn; return this; },
    };
    posts.push(request);
    return request;
  };

  const windowObj = {
    location: {
      href: locationHref || 'https://starexec.example/secure/edit/spacePermissions.jsp?id=10',
    },
  };
  const starObj = {
    mountTree(target, url, config) {
      mountArgs = [target, url, config];
    },
  };
  const context = vm.createContext({
    $,
    window: windowObj,
    document: { location: { reload() {} } },
    starexecRoot: '/',
    star: starObj,
    log() {},
    showMessage(...args) { messages.push(args); },
    parseReturnCode() { return true; },
  });
  vm.runInContext(SHARED_JS, context);
  for (const source of scripts) {
    vm.runInContext(source, context);
  }
  return {
    context,
    el: makeEl,
    gets,
    posts,
    messages,
    getReadyFn: () => readyFn,
    getMountArgs: () => mountArgs,
  };
}

test('spacePermissions ignores stale responses, blocks saving while permissions load, and handles perm:null', () => {
  const h = createHarness([SPACE_PERMISSIONS_JS]);
  const { context } = h;
  context.communityIdList = [];
  context.currentUserId = 1;
  context.spaceId = '10';
  context.curIsLeader = true;

  context.lastSelectedUserId = '42';
  context.resetPermissionSelectionState();
  assert.equal(h.el('#permCheckboxes').hidden, true);
  assert.equal(h.el('#savePermChanges').disabled, true);
  context.getPermissionDetails('42', '10');

  context.lastSelectedUserId = '43';
  context.resetPermissionSelectionState();
  context.getPermissionDetails('43', '10');
  assert.equal(h.gets.length, 2);
  assert.equal(h.el('#savePermChanges').disabled, true);

  context.changePermissions(false, false);
  assert.equal(h.posts.length, 0);
  assert.equal(h.messages.at(-1)[0], 'error');

  h.gets[0].callback({ perm: { addSolver: true, isLeader: false } });
  assert.equal(context.permissionSelectionState, 'pending');
  assert.equal(h.el('#addSolver').checked, false);

  h.gets[1].callback({
    perm: { addBenchmark: true, addSolver: false, isLeader: false },
  });
  assert.equal(context.permissionSelectionState, 'loaded');
  assert.equal(h.el('#addBench').checked, true);
  assert.equal(h.el('#addSolver').checked, false);
  assert.equal(h.el('#permCheckboxes').hidden, false);
  assert.equal(h.el('#savePermChanges').disabled, false);

  context.changePermissions(false, false);
  assert.equal(h.posts.length, 1);
  assert.equal(h.posts[0].url, '/services/space/10/edit/perm/43');
  assert.equal(h.posts[0].data.addBench, true);
  assert.equal(h.posts[0].data.addSolver, false);

  context.lastSelectedUserId = '44';
  context.resetPermissionSelectionState();
  context.getPermissionDetails('44', '10');
  h.gets[2].callback({ perm: null });
  assert.equal(context.permissionSelectionState, 'missing');
  assert.equal(h.el('#permCheckboxes').hidden, true);
  assert.equal(h.el('#savePermChanges').disabled, true);
  assert.equal(h.el('#addBench').checked, false);
  assert.equal(h.messages.at(-1)[1], 'permissions seem to be null');

  const postCount = h.posts.length;
  context.changePermissions(false, false);
  assert.equal(h.posts.length, postCount);
});

test('admin permissions page defines the shared callback, ignores stale responses, and guards posting', () => {
  const h = createHarness([ADMIN_PERMISSIONS_JS], {
    locationHref: 'https://starexec.example/secure/admin/permissions.jsp?id=42',
  });
  const { context } = h;
  h.getReadyFn().call(context);
  assert.equal(context.selected_user_id, '42');
  const select = h.getMountArgs()[2].select;

  select({ id: '10' });
  assert.equal(h.gets.length, 1);
  assert.equal(h.gets[0].url, '/services/permissions/details/42/10');
  assert.equal(h.el('#editPermissions').hidden, true);
  assert.equal(h.el('#editPermissions').disabled, true);
  assert.equal(h.el('#fieldStep1').hidden, true);

  h.gets[0].callback({ perm: { addSolver: true, isLeader: false } });
  assert.equal(context.permissionSelectionState, 'loaded');
  assert.equal(h.el('#addSolver').checked, true);
  assert.equal(h.el('#fieldStep1').hidden, false);
  assert.equal(h.el('#fieldStep2').hidden, true);
  assert.equal(h.el('#editPermissions').hidden, false);
  assert.equal(h.el('#editPermissions').disabled, false);

  context.initUI('42', '10');
  context.initUI('42', '10');
  h.el('#editPermissions').click();
  const dialog = h.el('#dialog-confirm-update');
  assert.ok(dialog.dialogOptions);
  const postsBefore = h.posts.length;
  dialog.dialogOptions.buttons.OK.call(dialog);
  assert.equal(h.posts.length, postsBefore + 1);
  assert.equal(h.posts.at(-1).url, '/services/space/10/edit/perm/42');

  select({ id: '20' });
  select({ id: '30' });
  assert.equal(h.gets.length, 3);
  h.gets[1].callback({ perm: { addSolver: true, addBenchmark: true, isLeader: false } });
  assert.equal(context.permissionSelectionState, 'pending');
  assert.equal(context.space_id, '30');

  h.gets[2].callback({ perm: { addBenchmark: true, isLeader: false } });
  assert.equal(context.permissionSelectionState, 'loaded');
  assert.equal(h.el('#addBench').checked, true);
  assert.equal(h.el('#addSolver').checked, false);

  select({ id: '40' });
  assert.equal(h.gets.length, 4);
  h.el('#editPermissions').click();
  const pendingDialog = h.el('#dialog-confirm-update');
  const postsBeforePending = h.posts.length;
  pendingDialog.dialogOptions.buttons.OK.call(pendingDialog);
  assert.equal(h.posts.length, postsBeforePending);
  assert.equal(h.messages.at(-1)[0], 'error');

  select({ id: '50' });
  assert.equal(h.gets.length, 5);
  assert.doesNotThrow(() => {
    h.gets[4].callback({ perm: null });
  });
  assert.equal(context.permissionSelectionState, 'missing');
  assert.equal(h.el('#fieldStep1').hidden, true);
  assert.equal(h.el('#fieldStep2').hidden, false);
  assert.equal(h.el('#editPermissions').hidden, true);
  assert.equal(h.el('#editPermissions').disabled, true);
  assert.equal(h.el('#addBench').checked, false);

  context.populatePermissionDetails({ perm: { addSolver: true } }, '42', '30');
  assert.equal(context.permissionSelectionState, 'missing');
});
