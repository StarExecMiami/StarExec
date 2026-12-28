const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const root = path.resolve(__dirname, '../..');
const jobJsPath = path.join(root, 'starexec-app/src/main/webapp/js/add/job.js');
const jobJsSource = fs.readFileSync(jobJsPath, 'utf8');

function extractFnBenchPaginationHandler(src) {
  const start = src.indexOf('function fnBenchPaginationHandler(');
  assert.ok(start >= 0, 'fnBenchPaginationHandler must exist in js/add/job.js');
  return src.slice(start);
}

function setupHandler(strictMode = false) {
  const posts = [];
  const messages = [];
  const table = { draw: 0, rows: [], accepted: 0 };

  const $ = {};
  $.post = (url, data, success, dataType) => {
    const req = {
      url,
      data,
      success,
      dataType,
      fail(fn) {
        this.failure = fn;
        return this;
      },
    };
    posts.push(req);
    return req;
  };

  const context = vm.createContext({
    $,
    parseReturnCode(resp) {
      if (resp && resp.success === false) {
        return false;
      }
      return true;
    },
    showMessage(type, text) {
      messages.push({ type, text });
    },
  });

  const body = (strictMode ? '"use strict";\n' : '') + extractFnBenchPaginationHandler(jobJsSource);
  vm.runInContext(body, context);

  function requestDraw(aoData) {
    const draw = ++table.draw;
    context.fnBenchPaginationHandler('/starexec/services/job/42/allbench/pagination', aoData, (page) => {
      // Mirrors bundled DataTables It() stale-echo check: if (+r < t.iDraw) return;
      if (+page.sEcho < table.draw) {
        return;
      }
      table.draw = +page.sEcho;
      table.rows = page.aaData;
      table.accepted++;
    });
    return draw;
  }

  return { context, posts, messages, table, requestDraw };
}

test('bundled DataTables drops responses whose sEcho is below current iDraw', () => {
  const dt = fs.readFileSync(
    path.join(root, 'starexec-app/src/main/webapp/js/lib/jquery.dataTables.min.js'),
    'utf8'
  );
  const it = dt.slice(dt.indexOf('function It('), dt.indexOf('function It(') + 1000);
  assert.match(it, /if\(\+r<t\.iDraw\)return/);
});

test('fnBenchPaginationHandler declares local s and does not leak a global variable', () => {
  const h = setupHandler(true);
  const draw = h.requestDraw([{ name: 'sEcho', value: 1 }]);
  h.posts[0].success({ sEcho: draw, iTotalRecords: 1, iTotalDisplayRecords: 1, aaData: [['bench-1']] });

  assert.equal(Object.hasOwn(h.context, 's'), false, 'fnBenchPaginationHandler must not leak implicit global s');
  assert.equal(h.table.accepted, 1);
  assert.deepEqual(h.table.rows, [['bench-1']]);
});

test('fnBenchPaginationHandler renders positive echoed draws and ignores application errors', () => {
  const h = setupHandler(true);
  const d1 = h.requestDraw([{ name: 'sEcho', value: 1 }]);
  h.posts[0].success({ sEcho: d1, iTotalRecords: 1, iTotalDisplayRecords: 1, aaData: [['b1']] });
  assert.equal(h.table.accepted, 1);

  const d2 = h.requestDraw([{ name: 'sEcho', value: 2 }]);
  h.posts[1].success({ sEcho: d2, iTotalRecords: 2, iTotalDisplayRecords: 2, aaData: [['b1'], ['b2']] });
  assert.equal(h.table.accepted, 2);
  assert.equal(h.table.rows.length, 2);

  h.requestDraw([{ name: 'sEcho', value: 3 }]);
  h.posts[2].success({ success: false, message: 'Permission denied' });
  assert.equal(h.table.accepted, 2);
});
