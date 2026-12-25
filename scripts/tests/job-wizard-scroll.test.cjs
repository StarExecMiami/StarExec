const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const jobSource = fs.readFileSync(
  path.join(__dirname, '../../starexec-app/src/main/webapp/js/add/job.js'),
  'utf8'
);

const communitySource = fs.readFileSync(
  path.join(__dirname, '../../starexec-app/src/main/webapp/js/edit/community.js'),
  'utf8'
);

function createJobWizardHarness(options = {}) {
  const { throwOnFocusOptions = false } = options;
  const events = [];
  const scrollCalls = [];
  const jqueryFocusCalls = [];
  const nativeFocusCalls = [];
  const timers = new Map();
  const clearedTimers = [];
  let nextTimerId = 1;
  let readyCallback = null;

  function makeNativeElement(id) {
    return {
      id,
      focus(opts) {
        if (throwOnFocusOptions && opts !== undefined) {
          throw new TypeError('preventScroll unsupported');
        }
        nativeFocusCalls.push({
          id,
          opts: opts && typeof opts === 'object' ? { ...opts } : opts,
        });
        events.push(`native-focus:${id}`);
      },
    };
  }

  const contentElement = makeNativeElement('content');
  const firstStepInputElement = makeNativeElement('txtJobName');
  const document = {
    getElementById(id) {
      if (id === 'content') {
        return contentElement;
      }
      return null;
    },
  };

  function $(selector) {
    const chain = {
      length: selector === '#fieldStep1 input:visible:first' ? 1 : 0,
      0: selector === '#fieldStep1 input:visible:first' ? firstStepInputElement : undefined,
      ready(cb) {
        readyCallback = cb;
        return chain;
      },
      attr(name) {
        if (selector === '#spaceIdInput') return '42';
        if (selector === '#remainingQuota') return '100';
        if (selector === 'meta[name="csrf-token"]' && name === 'content') return 'tok';
        if (selector === 'meta[name="csrf-header"]' && name === 'content') return 'X-CSRF-Token';
        return undefined;
      },
      prop() { return chain; },
      submit() { return chain; },
      hide() {
        events.push(`hide:${selector}`);
        return chain;
      },
      fadeIn() {
        events.push(`fadeIn:${selector}`);
        return chain;
      },
      fadeOut() {
        events.push(`fadeOut:${selector}`);
        return chain;
      },
      find() {
        return {
          each() {},
          remove() {},
          length: 0,
        };
      },
      focus(...args) {
        jqueryFocusCalls.push({ selector, args });
        events.push(`jquery-focus:${selector}`);
        return chain;
      },
      get(idx) {
        return idx === 0 ? chain[0] : undefined;
      },
    };
    return chain;
  }
  $.get = () => ({ fail() {} });

  function fakeSetTimeout(fn, delay) {
    const id = nextTimerId++;
    timers.set(id, { fn, delay });
    events.push(`setTimeout:${id}:${delay}`);
    return id;
  }

  function fakeClearTimeout(id) {
    if (timers.has(id)) {
      timers.delete(id);
      clearedTimers.push(id);
      events.push(`clearTimeout:${id}`);
    }
  }

  function flushTimers() {
    const pending = Array.from(timers.entries());
    timers.clear();
    for (const [, entry] of pending) {
      entry.fn();
    }
  }

  const context = vm.createContext({
    $,
    document,
    starexecRoot: '/starexec/',
    log() {},
    setTimeout: fakeSetTimeout,
    clearTimeout: fakeClearTimeout,
    window: {
      location: {},
      scrollTo(x, y) {
        scrollCalls.push({ x, y });
        events.push(`scrollTo:${x},${y}`);
      },
    },
    console: { log() {}, error() {} },
    fetch: async () => ({
      ok: true,
      status: 200,
      json: async () => ({ aaData: [['bench-1']] }),
    }),
  });

  vm.runInContext(jobSource, context);

  return {
    context,
    events,
    scrollCalls,
    jqueryFocusCalls,
    nativeFocusCalls,
    timers,
    clearedTimers,
    flushTimers,
    runReady() {
      context.checkIfLeafSpace = () => {};
      context.initUI = () => {};
      context.attachFormValidation = () => {};
      readyCallback();
    },
  };
}

test('updateProgress never focuses bottom action buttons across steps 0..4 and uses native preventScroll', () => {
  const h = createJobWizardHarness();
  const steps = [
    { progress: 0, benchMethodVal: 0, expectedFocus: 'txtJobName', expectedField: '#fieldStep1' },
    { progress: 1, benchMethodVal: 0, expectedFocus: 'content', expectedField: '#fieldSolverMethod' },
    { progress: 2, benchMethodVal: 0, expectedFocus: 'content', expectedField: '#fieldBenchMethod' },
    { progress: 3, benchMethodVal: 0, expectedFocus: 'content', expectedField: '#fieldSolverSelection' },
    { progress: 4, benchMethodVal: 1, expectedFocus: 'content', expectedField: '#fieldSelectBenchSpace' },
  ];

  for (const step of steps) {
    h.events.length = 0;
    h.scrollCalls.length = 0;
    h.nativeFocusCalls.length = 0;
    h.context.benchMethodVal = step.benchMethodVal;
    h.context.progress = step.progress;
    h.context.updateProgress();

    // scrollTo(0, 0) runs once after hiding old steps and starting fadeIn of the new fieldset
    assert.deepEqual(h.scrollCalls, [{ x: 0, y: 0 }]);
    const fadeInIdx = h.events.indexOf(`fadeIn:${step.expectedField}`);
    const scrollIdx = h.events.indexOf('scrollTo:0,0');
    assert.ok(fadeInIdx >= 0, `expected fadeIn for ${step.expectedField}`);
    assert.ok(scrollIdx > fadeInIdx, `expected scrollTo after fadeIn for step ${step.progress}`);

    h.flushTimers();
    assert.deepEqual(h.nativeFocusCalls, [
      { id: step.expectedFocus, opts: { preventScroll: true } },
    ]);
  }

  // Also check step 3 when benchMethodVal > 0 (Next button visible instead of Submit)
  h.scrollCalls.length = 0;
  h.nativeFocusCalls.length = 0;
  h.context.benchMethodVal = 1;
  h.context.progress = 3;
  h.context.updateProgress();
  assert.deepEqual(h.scrollCalls, [{ x: 0, y: 0 }]);
  h.flushTimers();
  assert.deepEqual(h.nativeFocusCalls, [{ id: 'content', opts: { preventScroll: true } }]);

  // Never called jQuery .focus() on #btnPrev, #btnNext, #btnDone or anything else
  assert.deepEqual(h.jqueryFocusCalls, []);
});

test('calling updateProgress twice on the same step does not scroll or move focus again', () => {
  const h = createJobWizardHarness();

  // Transition into step 3
  h.context.benchMethodVal = 0;
  h.context.progress = 3;
  h.context.updateProgress();
  h.flushTimers();

  assert.equal(h.scrollCalls.length, 1);
  assert.equal(h.nativeFocusCalls.length, 1);

  // Repeat updateProgress() without changing step (e.g. control refresh in place)
  h.context.updateProgress();
  h.flushTimers();

  assert.equal(h.scrollCalls.length, 1, 'same-step updateProgress must not re-scroll');
  assert.equal(h.nativeFocusCalls.length, 1, 'same-step updateProgress must not re-focus');
  assert.equal(h.timers.size, 0);
});

test('rapid step transitions cancel pending focus timers and only focus the final step', () => {
  const h = createJobWizardHarness();

  h.context.progress = 0;
  h.context.updateProgress();
  assert.equal(h.timers.size, 1);

  h.context.progress = 1;
  h.context.updateProgress();
  assert.equal(h.timers.size, 1);
  assert.deepEqual(h.clearedTimers, [1]);

  h.context.progress = 3;
  h.context.updateProgress();
  assert.equal(h.timers.size, 1);
  assert.deepEqual(h.clearedTimers, [1, 2]);

  h.flushTimers();
  assert.deepEqual(h.nativeFocusCalls, [
    { id: 'content', opts: { preventScroll: true } },
  ]);
});

test('document ready does not schedule a duplicate initial focus timeout', () => {
  const h = createJobWizardHarness();
  h.runReady();
  assert.equal(h.timers.size, 0);
  assert.deepEqual(h.jqueryFocusCalls, []);
  assert.deepEqual(h.nativeFocusCalls, []);
});

test('focusWithoutScroll falls back to native focus() if preventScroll options throw', () => {
  const h = createJobWizardHarness({ throwOnFocusOptions: true });
  h.context.progress = 3;
  h.context.updateProgress();
  h.flushTimers();
  assert.deepEqual(h.nativeFocusCalls, [{ id: 'content', opts: undefined }]);
});

test('edit/community.js .processorFile change only blurs and focuses the changed input', () => {
  const handlers = {};
  const ops = [];
  const classSelectorOps = [];

  function makeInputWrapper(inputId) {
    const wrapper = {
      blur() {
        ops.push(`blur:${inputId}`);
        return wrapper;
      },
      focus() {
        ops.push(`focus:${inputId}`);
        return wrapper;
      },
    };
    return wrapper;
  }

  function $(selector) {
    if (selector && typeof selector === 'object' && selector.__id) {
      return makeInputWrapper(selector.__id);
    }
    const chain = {
      on(event, fn) {
        handlers[`${selector}:${event}`] = fn;
        return chain;
      },
      blur() {
        classSelectorOps.push(`blur:${selector}`);
        return chain;
      },
      focus() {
        classSelectorOps.push(`focus:${selector}`);
        return chain;
      },
      attr() { return '255'; },
      validate() { return chain; },
      ready() { return chain; },
    };
    return chain;
  }
  $.each = (arr, fn) => arr.forEach((item, idx) => fn(idx, item));

  const context = vm.createContext({
    $,
    document: {},
    window: {},
    starexecRoot: '/starexec/',
    addValidators() {},
    getPrimDescRegex() { return '.*'; },
    log() {},
  });

  vm.runInContext(communitySource, context);
  context.attachFormValidation();

  const changeHandler = handlers['.processorFile:change'];
  assert.equal(typeof changeHandler, 'function', 'expected .processorFile change handler');

  const firstProcessorInput = { __id: 'processor-file-1' };
  changeHandler.call(firstProcessorInput);

  assert.deepEqual(ops, ['blur:processor-file-1', 'focus:processor-file-1']);
  assert.deepEqual(classSelectorOps, [], 'must not blur/focus all .processorFile inputs');
});
