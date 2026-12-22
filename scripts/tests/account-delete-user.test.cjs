const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const source = fs.readFileSync(path.join(__dirname,
  '../../starexec-app/src/main/webapp/js/edit/account.js'), 'utf8');

function setup(parseResult) {
  const posts = [];
  const redirects = [];
  const errors = [];
  const parsedCodes = [];
  let reloads = 0;
  const elements = new Map();
  let readyCallback = null;
  const el = selector => {
    if (!elements.has(selector)) {
      const listeners = {};
      elements.set(selector, {
        value: '',
        textContent: selector === '#deleteUser' ? 'Delete User' : '',
        props: {},
        attrs: {},
        classes: new Set(selector === '#deleteUserStatus' ? ['hidden'] : []),
        visible: selector !== '#deleteUserStatus',
        listeners,
        ready(fn) { readyCallback = fn; },
        click(fn) {
          if (typeof fn === 'function') {
            listeners.click = fn;
          } else if (listeners.click) {
            listeners.click();
          }
          return this;
        },
        on(evt, fn) { listeners[evt] = fn; return this; },
        val(v) {
          if (arguments.length === 0) return this.value;
          this.value = v;
          return this;
        },
        text(v) {
          if (arguments.length === 0) return this.textContent;
          this.textContent = v;
          return this;
        },
        attr(k, v) {
          if (arguments.length === 1) return this.attrs[k] || '';
          this.attrs[k] = v;
          return this;
        },
        find() { return this; },
        each() { return this; },
        data() { return 42; },
        expandable() { return this; },
        dataTable() { return this; },
        validate() { return this; },
        submit() { return this; },
        hide() { this.visible = false; return this; },
        show() { this.visible = true; return this; },
        addClass(c) { this.classes.add(c); return this; },
        removeClass(c) { this.classes.delete(c); return this; },
        prop(k, v) {
          if (arguments.length === 1) return this.props[k];
          this.props[k] = v;
          return this;
        },
        children() { return this; },
        dialog(opts) {
          if (opts === 'close') {
            this.dialogClosed = true;
            return this;
          }
          this.dialogOptions = opts;
          return this;
        },
      });
    }
    return elements.get(selector);
  };
  const $ = element => {
    if (element && typeof element === 'object') {
      return element.dialog ? element : el(element);
    }
    return el(element);
  };
  $.validator = {
    passwordStrengthMeter() {},
    addMethod() {},
  };
  $.post = (url, data, callback, dataType) => {
    const request = {
      url,
      data,
      callback: typeof data === 'function' ? data : callback,
      dataType,
    };
    posts.push(request);
    return {
      fail(handler) {
        request.reject = handler;
        return this;
      },
    };
  };
  const context = vm.createContext({
    $,
    document: {},
    starexecRoot: '/starexec/',
    defaultPageSize: 10,
    log() {},
    addValidators() {},
    getDataTablesDom: () => 'rt',
    fnSolverPaginationHandler() {},
    fnBenchmarkPaginationHandler() {},
    parseReturnCode(code) {
      parsedCodes.push(code);
      return typeof parseResult === 'function' ? parseResult(code) : parseResult;
    },
    showMessage: (...args) => errors.push(args),
    location: {
      reload() { reloads += 1; },
    },
    window: {
      location: {
        replace: url => redirects.push(url),
      },
    },
  });
  vm.runInContext(source, context);
  return {
    context,
    posts,
    redirects,
    errors,
    parsedCodes,
    el,
    initReady: () => readyCallback && readyCallback(),
    getReloads: () => reloads,
  };
}

test('sendDeleteUserRequest redirects only when parseReturnCode indicates success', () => {
  const failed = setup(code => Boolean(code && code.success));
  failed.context.sendDeleteUserRequest(44);
  assert.equal(failed.posts.length, 1);
  assert.equal(failed.posts[0].url, '/starexec/services/delete/user/44');
  failed.posts[0].callback({ success: false, message: 'Unable to delete user.' });
  assert.equal(failed.parsedCodes.length, 1);
  assert.deepEqual(failed.redirects, []);

  const succeeded = setup(code => Boolean(code && code.success));
  succeeded.context.sendDeleteUserRequest(42);
  assert.equal(succeeded.posts.length, 1);
  assert.equal(succeeded.posts[0].url, '/starexec/services/delete/user/42');
  succeeded.posts[0].callback({ success: true, message: 'The user has been successfully deleted.' });
  assert.equal(succeeded.parsedCodes.length, 1);
  assert.deepEqual(succeeded.redirects, ['/starexec/']);
});

test('sendDeleteUserRequest reports internal error and does not redirect when request fails', () => {
  const { context, posts, redirects, errors, el } = setup(true);
  context.sendDeleteUserRequest(50);
  assert.equal(el('#deleteUser').props.disabled, true);
  assert.equal(el('#deleteUser').textContent, 'Deleting User...');
  assert.equal(el('#deleteUserStatus').visible, true);
  assert.equal(el('#deleteUserStatus').classes.has('hidden'), false);
  posts[0].reject();
  assert.deepEqual(redirects, []);
  assert.deepEqual(errors, [['error', 'Internal error deleting user', 5000]]);
  assert.equal(el('#deleteUser').props.disabled, false);
  assert.equal(el('#deleteUser').textContent, 'Delete User');
  assert.equal(el('#deleteUserStatus').visible, false);
  assert.equal(el('#deleteUserStatus').classes.has('hidden'), true);
});

test('sendDeleteUserRequest disables button, blocks duplicate submits, and keeps disabled on success', () => {
  const { context, posts, redirects, el, initReady } = setup(code => Boolean(code && code.success));
  initReady();

  el('#deleteUser').click();
  const dialog = el('#dialog-confirm-delete');
  assert.ok(dialog.dialogOptions && dialog.dialogOptions.buttons && dialog.dialogOptions.buttons.yes);

  // Confirm once -> sends request and disables controls
  dialog.dialogOptions.buttons.yes.call(dialog);
  assert.equal(posts.length, 1);
  assert.equal(el('#deleteUser').props.disabled, true);
  assert.equal(el('#deleteUser').attrs['aria-busy'], 'true');
  assert.equal(el('#deleteUser').textContent, 'Deleting User...');
  assert.equal(el('#deleteUserStatus').visible, true);

  // Rapid duplicate clicks on confirm button, #deleteUser, or direct call must be ignored
  dialog.dialogOptions.buttons.yes.call(dialog);
  el('#deleteUser').click();
  context.sendDeleteUserRequest(42);
  assert.equal(posts.length, 1);

  // On success: keep disabled during redirect
  posts[0].callback({ success: true, message: 'The user has been successfully deleted.' });
  assert.deepEqual(redirects, ['/starexec/']);
  assert.equal(el('#deleteUser').props.disabled, true);
});

test('sendDeleteUserRequest restores button and hides status when server returns success=false', () => {
  const { context, posts, redirects, el } = setup(code => Boolean(code && code.success));
  context.sendDeleteUserRequest(44);
  assert.equal(el('#deleteUser').props.disabled, true);
  assert.equal(el('#deleteUserStatus').visible, true);

  posts[0].callback({ success: false, message: 'Cannot delete this user yet.' });
  assert.deepEqual(redirects, []);
  assert.equal(el('#deleteUser').props.disabled, false);
  assert.equal(el('#deleteUser').attrs['aria-busy'], 'false');
  assert.equal(el('#deleteUser').textContent, 'Delete User');
  assert.equal(el('#deleteUserStatus').visible, false);
  assert.equal(el('#deleteUserStatus').classes.has('hidden'), true);

  // Can retry after failure
  context.sendDeleteUserRequest(44);
  assert.equal(posts.length, 2);
});

test('sendDeleteUserRequest shows reload guidance on HTTP 504 or request timeout', () => {
  const on504 = setup(true);
  on504.context.sendDeleteUserRequest(51);
  on504.posts[0].reject({ status: 504 }, 'error', 'Gateway Timeout');
  assert.deepEqual(on504.redirects, []);
  assert.equal(on504.el('#deleteUser').props.disabled, false);
  assert.equal(on504.el('#deleteUserStatus').visible, false);
  assert.equal(on504.errors.length, 1);
  assert.equal(on504.errors[0][0], 'error');
  assert.match(on504.errors[0][1], /timed out/i);
  assert.match(on504.errors[0][1], /reload/i);

  const onTimeout = setup(true);
  onTimeout.context.sendDeleteUserRequest(52);
  onTimeout.posts[0].reject({ status: 0 }, 'timeout', 'timeout');
  assert.deepEqual(onTimeout.redirects, []);
  assert.equal(onTimeout.el('#deleteUser').props.disabled, false);
  assert.equal(onTimeout.el('#deleteUserStatus').visible, false);
  assert.equal(onTimeout.errors.length, 1);
  assert.equal(onTimeout.errors[0][0], 'error');
  assert.match(onTimeout.errors[0][1], /timed out/i);
  assert.match(onTimeout.errors[0][1], /reload/i);
});

test('#saveProfile validates via parseReturnCode, never hardcodes success toast, and handles failure', () => {
  const denied = setup(code => Boolean(code && code.success));
  denied.initReady();
  denied.el('#saveProfile').click();
  assert.equal(denied.posts.length, 1);
  assert.equal(denied.posts[0].url, '/starexec/secure/add/profile');
  denied.posts[0].callback({ success: false, message: 'Invalid timeout' });
  assert.equal(denied.parsedCodes.length, 1);
  assert.equal(denied.getReloads(), 0);
  assert.ok(!denied.errors.some(e => e[0] === 'success'));

  const invalidJson = setup(true);
  invalidJson.initReady();
  invalidJson.el('#saveProfile').click();
  invalidJson.posts[0].callback('{bad');
  assert.equal(invalidJson.getReloads(), 0);
  assert.equal(invalidJson.errors[0][0], 'error');

  const emptySuccess = setup(code => code && code.success === undefined ? true : Boolean(code && code.success));
  emptySuccess.initReady();
  emptySuccess.el('#saveProfile').click();
  emptySuccess.posts[0].callback('');
  assert.equal(emptySuccess.getReloads(), 1);
  assert.deepEqual(emptySuccess.errors, []);

  const failed = setup(true);
  failed.initReady();
  failed.el('#saveProfile').click();
  failed.posts[0].reject({}, 'error', 'Bad Request');
  assert.equal(failed.getReloads(), 0);
  assert.equal(failed.errors[0][0], 'error');
});

test('#createProfile validates via parseReturnCode, never hardcodes success toast, and handles failure', () => {
  const denied = setup(code => Boolean(code && code.success));
  denied.initReady();
  denied.el('#createProfile').click();
  const dialog = denied.el('#dialog-createSettingsProfile');
  let closed = false;
  dialog.dialog = function(arg) {
    if (arg === 'close') {
      closed = true;
      return this;
    }
    this.dialogOptions = arg;
    return this;
  };
  denied.el('#createProfile').click();
  dialog.dialogOptions.buttons.create.call(dialog);
  assert.equal(closed, true);
  assert.equal(denied.posts.length, 1);
  assert.equal(denied.posts[0].url, '/starexec/secure/add/profile');
  denied.posts[0].callback(JSON.stringify({ success: false, message: 'Denied' }));
  assert.equal(denied.parsedCodes.length, 1);
  assert.equal(denied.getReloads(), 0);
  assert.ok(!denied.errors.some(e => e[0] === 'success'));

  const succeeded = setup(code => code && code.success === undefined ? true : Boolean(code && code.success));
  succeeded.initReady();
  succeeded.el('#createProfile').click();
  const okDialog = succeeded.el('#dialog-createSettingsProfile');
  okDialog.dialog = function(arg) {
    if (arg === 'close') return this;
    this.dialogOptions = arg;
    return this;
  };
  succeeded.el('#createProfile').click();
  okDialog.dialogOptions.buttons.create.call(okDialog);
  succeeded.posts[0].callback('');
  assert.equal(succeeded.getReloads(), 1);
  assert.deepEqual(succeeded.errors, []);

  const forbidden = setup(true);
  forbidden.initReady();
  forbidden.el('#createProfile').click();
  const fbDialog = forbidden.el('#dialog-createSettingsProfile');
  fbDialog.dialog = function(arg) {
    if (arg === 'close') return this;
    this.dialogOptions = arg;
    return this;
  };
  forbidden.el('#createProfile').click();
  fbDialog.dialogOptions.buttons.create.call(fbDialog);
  forbidden.posts[0].reject({ statusText: 'Forbidden' }, 'error', 'Forbidden');
  assert.equal(forbidden.getReloads(), 0);
  assert.equal(forbidden.errors[0][0], 'error');
});
