const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

function readJs(relPath) {
  return fs.readFileSync(
    path.join(__dirname, '../../starexec-app/src/main/webapp/js', relPath),
    'utf8'
  );
}

function splitEventName(eventName) {
  const parts = String(eventName).split('.');
  return { name: parts[0], namespace: parts.slice(1).join('.') };
}

function defaultPrimitiveSelectionSetup() {
  const rows = [];
  const handlers = [];
  const messages = [];
  let primTableOptions = null;

  function makeCollection(items) {
    const collection = {
      length: items.length,
      removeClass(name) {
        items.forEach(item => item.removeClass && item.removeClass(name));
        return collection;
      },
      find(selector) {
        if (selector === '.row_selected') {
          return makeCollection(rows.filter(row => row.hasClass('row_selected')));
        }
        if (selector === 'tr') {
          return makeCollection(rows);
        }
        if (selector === 'input') {
          return makeCollection(items.map(item => ({
            value: item.value,
            attr(name) {
              return name === 'value' ? this.value : undefined;
            }
          })));
        }
        return makeCollection([]);
      },
      attr(name) {
        if (!items.length) return undefined;
        if (typeof items[0].attr === 'function') return items[0].attr(name);
        return name === 'value' ? items[0].value : undefined;
      }
    };
    return collection;
  }

  function addRow(value) {
    const row = {
      value,
      classes: new Set(),
      hasClass(name) {
        return this.classes.has(name);
      },
      addClass(name) {
        this.classes.add(name);
        return this;
      },
      removeClass(name) {
        if (!name) {
          this.classes.clear();
        } else {
          this.classes.delete(name);
        }
        return this;
      },
      find(selector) {
        if (selector === 'input') {
          return makeCollection([{
            value,
            attr(name) {
              return name === 'value' ? this.value : undefined;
            }
          }]);
        }
        return makeCollection([]);
      }
    };
    rows.push(row);
    return row;
  }

  const prims = {
    on(event, selector, handler) {
      const parsed = splitEventName(event);
      handlers.push({
        event: parsed.name,
        namespace: parsed.namespace,
        selector,
        handler
      });
      return this;
    },
    off(event, selector) {
      const parsed = splitEventName(event);
      for (let i = handlers.length - 1; i >= 0; i--) {
        const current = handlers[i];
        if (current.event === parsed.name &&
            current.selector === selector &&
            (!parsed.namespace || current.namespace === parsed.namespace)) {
          handlers.splice(i, 1);
        }
      }
      return this;
    },
    find(selector) {
      if (selector === '.row_selected') {
        return makeCollection(rows.filter(row => row.hasClass('row_selected')));
      }
      if (selector === 'tr') {
        return makeCollection(rows);
      }
      return makeCollection([]);
    },
    dataTable(options) {
      primTableOptions = options;
      if (options && typeof options.fnDrawCallback === 'function') {
        options.fnDrawCallback();
      }
      return {};
    }
  };

  const elements = new Map();
  function makeElement(selector) {
    if (!elements.has(selector)) {
      const element = {
        selector,
        button() {
          return element;
        },
        click() {
          return element;
        },
        attr(name) {
          if (name === 'value') {
            return selector === '#settingType' ? 'user' : '7';
          }
          return undefined;
        }
      };
      elements.set(selector, element);
    }
    return elements.get(selector);
  }

  const document = {};
  const $ = selector => {
    if (selector === '#prims') return prims;
    if (selector === document) return { ready() {} };
    if (selector && typeof selector === 'object') return selector;
    return makeElement(String(selector));
  };

  const context = vm.createContext({
    $,
    document,
    starexecRoot: '/starexec/',
    defaultPageSize: 10,
    getDataTablesDom: () => 'rt',
    parseReturnCode: code => !code || code.success !== false,
    handleAjaxError: () => {},
    showMessage: (...args) => messages.push(args),
    createDialog: () => {},
    destroyDialog: () => {},
    window: { location: {} }
  });
  vm.runInContext(readJs('edit/defaultPrimitive.js'), context);

  function triggerMousedown(row) {
    handlers
      .filter(handler => handler.event === 'mousedown' && handler.selector === 'tr')
      .forEach(handler => handler.handler.call(row));
  }

  return {
    context,
    addRow,
    triggerMousedown,
    messages,
    handlerCount: () => handlers.length,
    redraw: () => primTableOptions.fnDrawCallback()
  };
}

test('defaultPrimitive row selection uses one delegated handler across draws', () => {
  const h = defaultPrimitiveSelectionSetup();
  h.context.initUI();
  const rowA = h.addRow('42');
  const rowB = h.addRow('43');
  h.redraw();
  h.redraw();

  assert.equal(h.handlerCount(), 1);

  h.triggerMousedown(rowA);
  assert.equal(rowA.hasClass('row_selected'), true);
  assert.equal(h.context.primSelected(), '42');

  h.triggerMousedown(rowB);
  assert.equal(rowA.hasClass('row_selected'), false);
  assert.equal(rowB.hasClass('row_selected'), true);
  assert.equal(h.context.primSelected(), '43');

  h.context.attachRowSelectionHandlers();
  h.context.attachRowSelectionHandlers();
  assert.equal(h.handlerCount(), 1);

  h.triggerMousedown(rowB);
  assert.equal(rowB.hasClass('row_selected'), false);
  assert.equal(h.context.primSelected(), -1);
});

function defaultPrimitivePaginationSetup({ settingType, primId }) {
  const posts = [];
  const errors = [];
  const document = {};
  const $ = selector => {
    if (selector === document) return { ready() {} };
    return {
      attr(name) {
        if (name !== 'value') return undefined;
        if (selector === '#settingType') return settingType;
        if (selector === '#primId') return primId;
        return undefined;
      }
    };
  };
  $.post = (url, data, callback, dataType) => {
    const request = {
      url,
      data,
      callback,
      dataType,
      failHandler: null,
      fail(handler) {
        this.failHandler = handler;
        return this;
      }
    };
    posts.push(request);
    return request;
  };
  const context = vm.createContext({
    $,
    document,
    starexecRoot: '/starexec/',
    parseReturnCode: code => !code || code.success !== false,
    handleAjaxError: status => errors.push(status),
    showMessage: () => {}
  });
  vm.runInContext(readJs('edit/defaultPrimitive.js'), context);
  return { context, posts, errors };
}

test('defaultPrimitive pagination queries user profiles and always completes the table callback', () => {
  const h = defaultPrimitivePaginationSetup({ settingType: 'user', primId: '7' });
  h.context.primType = 'solver';
  const pages = [];
  const announce = page => pages.push(page);

  h.context.fnPaginationHandler(
    '/starexec/services/space/',
    [{ name: 'sEcho', value: 5 }],
    announce
  );
  assert.equal(h.posts.length, 1);
  assert.equal(h.posts[0].url, '/starexec/services/users/solvers/pagination');
  h.posts[0].callback({
    sEcho: 5,
    iTotalRecords: 1,
    iTotalDisplayRecords: 1,
    aaData: [['Solver']]
  });
  assert.equal(pages.length, 1);
  assert.deepEqual(Array.from(pages[0].aaData), [['Solver']]);

  h.context.fnPaginationHandler(
    '/starexec/services/space/',
    [{ name: 'sEcho', value: 6 }],
    announce
  );
  h.posts[1].failHandler({}, 'error');
  assert.equal(pages.length, 2);
  assert.deepEqual(JSON.parse(JSON.stringify(pages[1])), {
    sEcho: 6,
    iTotalRecords: 0,
    iTotalDisplayRecords: 0,
    aaData: []
  });
  assert.deepEqual(h.errors, ['error']);

  h.context.parseReturnCode = () => false;
  h.context.fnPaginationHandler(
    '/starexec/services/space/',
    [{ name: 'sEcho', value: 7 }],
    announce
  );
  h.posts[2].callback({ success: false });
  assert.equal(pages.length, 3);
  assert.equal(pages[2].sEcho, 7);
  assert.deepEqual(Array.from(pages[2].aaData), []);

  const space = defaultPrimitivePaginationSetup({ settingType: 'comm', primId: '12' });
  space.context.primType = 'benchmark';
  space.context.fnPaginationHandler(
    '/starexec/services/space/',
    [{ name: 'sEcho', value: 8 }],
    () => {}
  );
  assert.equal(space.posts.length, 1);
  assert.equal(space.posts[0].url, '/starexec/services/space/12/benchmarks/pagination');
});

function adminJobSetup() {
  let readyFn = null;
  const elements = new Map();
  const posts = [];
  const messages = [];
  const dialogs = [];

  function makeElement(selector) {
    if (!elements.has(selector)) {
      const element = {
        selector,
        clickHandler: null,
        button() {
          return element;
        },
        click(fn) {
          if (typeof fn === 'function') {
            element.clickHandler = fn;
          } else if (element.clickHandler) {
            element.clickHandler();
          }
          return element;
        },
        dataTable() {
          return element;
        },
        dialog(arg) {
          if (arg === 'close') {
            element.closed = true;
          }
          return element;
        }
      };
      elements.set(selector, element);
    }
    return elements.get(selector);
  }

  const $ = selector => {
    if (selector && typeof selector === 'object') {
      if (typeof selector.dialog === 'function') return selector;
      return makeElement('#object');
    }
    return makeElement(String(selector));
  };
  $.post = (url, callback, dataType) => {
    const request = {
      url,
      callback,
      dataType,
      failHandler: null,
      fail(handler) {
        this.failHandler = handler;
        return this;
      }
    };
    posts.push(request);
    return request;
  };

  const star = {
    DataTableConfig: function(options) {
      return options;
    },
    format: {},
    openDialog(config, text) {
      dialogs.push({ config, text });
    }
  };

  const context = vm.createContext({
    $,
    jQuery: fn => {
      readyFn = fn;
    },
    document: { location: { reload() {} } },
    starexecRoot: '/starexec/',
    star,
    parseReturnCode: code => !code || code.success !== false,
    showMessage: (...args) => messages.push(args),
    setTimeout: () => 1
  });
  vm.runInContext(readJs('admin/job.js'), context);
  readyFn($);
  return { el: makeElement, posts, messages, dialogs };
}

test('admin job pause and resume confirmations close the open dialog on OK', () => {
  const h = adminJobSetup();

  h.el('#pauseAll').click();
  assert.equal(h.dialogs.length, 1);
  const pauseDialog = {
    closed: false,
    dialog(arg) {
      if (arg === 'close') this.closed = true;
      return this;
    }
  };
  h.dialogs[0].config.buttons.OK.call(pauseDialog);
  assert.equal(pauseDialog.closed, true);
  assert.equal(h.posts[0].url, '/starexec/services/admin/pauseAll/');
  h.posts[0].failHandler();
  assert.equal(h.messages[0][0], 'error');

  h.el('#resumeAll').click();
  assert.equal(h.dialogs.length, 2);
  const resumeDialog = {
    closed: false,
    dialog(arg) {
      if (arg === 'close') this.closed = true;
      return this;
    }
  };
  h.dialogs[1].config.buttons.OK.call(resumeDialog);
  assert.equal(resumeDialog.closed, true);
  assert.equal(h.posts[1].url, '/starexec/services/admin/resumeAll/');
  h.posts[1].failHandler();
  assert.equal(h.messages[1][0], 'error');
});

function clusterDetailsSetup() {
  const gets = [];
  const messages = [];
  const elements = new Map();
  const document = {};

  function makeElement(selector) {
    if (!elements.has(selector)) {
      const element = {
        selector,
        value: '',
        textValue: '',
        visible: true,
        htmlValue: '',
        cssValue: null,
        val(value) {
          if (arguments.length === 0) return this.value;
          this.value = value;
          return this;
        },
        text(value) {
          if (arguments.length === 0) return this.textValue;
          this.textValue = value;
          return this;
        },
        html(value) {
          if (arguments.length === 0) return this.htmlValue;
          this.htmlValue = value;
          return this;
        },
        show() {
          this.visible = true;
          return this;
        },
        hide() {
          this.visible = false;
          return this;
        },
        css(name, value) {
          if (arguments.length === 1) return this.cssValue;
          this.cssValue = value;
          return this;
        },
        on() {
          return this;
        },
        off() {
          return this;
        },
        dataTable() {
          return {
            api: () => ({
              ajax: {
                url: () => ({
                  load() {}
                })
              }
            }),
            DataTable: () => ({
              ajax: {
                reload() {}
              }
            })
          };
        }
      };
      elements.set(selector, element);
    }
    return elements.get(selector);
  }

  const $ = selector => {
    if (typeof selector === 'function') return undefined;
    if (selector === document) return { ready() {} };
    if (selector && typeof selector === 'object') return selector;
    return makeElement(String(selector));
  };
  $.get = (url, data, done) => {
    const request = {
      url,
      data,
      doneCallback: typeof data === 'function' ? data : done,
      failCallback: null,
      done(fn) {
        this.doneCallback = fn;
        return this;
      },
      fail(fn) {
        this.failCallback = fn;
        return this;
      },
      resolve(payload) {
        if (typeof this.doneCallback === 'function') {
          this.doneCallback(payload);
        }
      },
      reject(jqXHR) {
        if (typeof this.failCallback === 'function') {
          this.failCallback(jqXHR);
        }
      }
    };
    gets.push(request);
    return request;
  };

  const context = vm.createContext({
    $,
    jQuery: $,
    document,
    starexecRoot: '/',
    star: {},
    window: {
      setInterval: () => 1,
      clearInterval: () => {}
    },
    setInterval: () => 1,
    clearInterval: () => {},
    clearTimeout: () => {},
    setTimeout: () => 1,
    parseReturnCode: code => !code || code.success !== false,
    showMessage: (...args) => messages.push(args)
  });
  vm.runInContext(readJs('explore/cluster.js'), context);
  context.jobPairTable = {
    fnClearTable() {},
    fnDraw() {}
  };

  return {
    context,
    gets,
    messages,
    el: makeElement,
    findGet(suffix) {
      return gets.find(request => request.url.endsWith(suffix));
    }
  };
}

test('cluster getDetails ignores delayed responses from an earlier selection and hides the loader on errors', () => {
  const h = clusterDetailsSetup();
  h.context.getDetails('10', 'active_queue', null);
  const descA = h.findGet('/services/queue/10/getDesc');
  const detailsA = h.findGet('/services/cluster/queues/details/10');
  const loadsA = h.findGet('/services/cluster/loads/10');
  assert.ok(descA && detailsA && loadsA);

  h.context.getDetails('20', 'active_queue', null);
  const descB = h.findGet('/services/queue/20/getDesc');
  const detailsB = h.findGet('/services/cluster/queues/details/20');
  const loadsB = h.findGet('/services/cluster/loads/20');
  assert.ok(descB && detailsB && loadsB);

  descB.resolve('Queue B description');
  detailsB.resolve({ name: 'workerB.example', cpuTimeout: 60 });
  loadsB.resolve('loads B');
  assert.equal(h.el('#workerName').text(), 'workerB');
  assert.equal(h.el('#queueID').text(), 'id = 20');
  assert.equal(h.el('#queueDescriptionText').text(), 'Queue B description');
  assert.equal(h.el('#loadOutput').val(), 'loads B');
  assert.equal(h.el('#loader').visible, false);

  descA.resolve('Queue A description');
  detailsA.resolve({ name: 'workerA.example', cpuTimeout: 60 });
  loadsA.resolve('loads A');
  assert.equal(h.el('#workerName').text(), 'workerB');
  assert.equal(h.el('#queueID').text(), 'id = 20');
  assert.equal(h.el('#queueDescriptionText').text(), 'Queue B description');
  assert.equal(h.el('#loadOutput').val(), 'loads B');

  h.context.getDetails('30', 'active_queue', null);
  const detailsC = h.findGet('/services/cluster/queues/details/30');
  h.context.getDetails('40', 'active_queue', null);
  const detailsD = h.findGet('/services/cluster/queues/details/40');
  assert.equal(h.el('#loader').visible, true);

  detailsC.reject({ status: 500 });
  assert.equal(h.el('#loader').visible, true);
  assert.equal(h.messages.length, 0);
  detailsD.reject({ status: 500 });
  assert.equal(h.el('#loader').visible, false);
  assert.equal(h.messages.length, 1);
  assert.equal(h.messages[0][0], 'error');
});

function queueGraphSetup() {
  const ajaxCalls = [];
  const timers = new Map();
  const charts = [];
  const elements = new Map();
  const document = {};
  let timerId = 0;

  function makeElement(selector) {
    if (!elements.has(selector)) {
      const element = {
        selector,
        0: {
          getContext: () => ({})
        },
        off() {
          return element;
        },
        on() {
          return element;
        }
      };
      elements.set(selector, element);
    }
    return elements.get(selector);
  }

  const $ = selector => {
    if (typeof selector === 'function') return undefined;
    if (selector === document) return { ready() {} };
    return makeElement(String(selector));
  };
  $.ajax = options => {
    const request = {
      options,
      doneCallback: null,
      failCallback: null,
      alwaysCallback: null,
      done(fn) {
        this.doneCallback = fn;
        return this;
      },
      fail(fn) {
        this.failCallback = fn;
        return this;
      },
      always(fn) {
        this.alwaysCallback = fn;
        return this;
      },
      resolve(payload) {
        if (typeof this.doneCallback === 'function') {
          this.doneCallback(payload);
        }
        if (typeof this.alwaysCallback === 'function') {
          this.alwaysCallback();
        }
      }
    };
    ajaxCalls.push(request);
    return request;
  };

  function Chart(ctx, config) {
    this.data = config.data;
    this.updateCalls = 0;
    this.update = () => {
      this.updateCalls += 1;
    };
    charts.push(this);
  }
  Chart.defaults = {};

  const context = vm.createContext({
    $,
    jQuery: $,
    document,
    starexecRoot: '/',
    star: {},
    Chart,
    setTimeout(fn, delay) {
      const id = ++timerId;
      timers.set(id, { fn, delay });
      return id;
    },
    clearTimeout(id) {
      timers.delete(id);
    }
  });
  vm.runInContext(readJs('explore/cluster.js'), context);

  return { context, ajaxCalls, timers, charts };
}

test('QueueGraph discards metrics responses for a queue that is no longer selected', () => {
  const h = queueGraphSetup();
  h.context.star.QueueGraph.init('10');
  assert.equal(h.ajaxCalls.length, 1);
  assert.equal(
    h.ajaxCalls[0].options.url,
    '/services/cluster/queues/10/metrics/history'
  );

  h.context.star.QueueGraph.setQueue('20');
  assert.equal(h.ajaxCalls.length, 1);

  h.ajaxCalls[0].resolve({
    data: [{ time: '2026-01-01T00:00:00Z', size: 111 }]
  });
  assert.equal(h.charts.length, 0);
  assert.equal(h.timers.size, 0);
  assert.equal(h.ajaxCalls.length, 2);
  assert.equal(
    h.ajaxCalls[1].options.url,
    '/services/cluster/queues/20/metrics/history'
  );

  h.ajaxCalls[1].resolve({
    data: [{ time: '2026-01-01T00:00:00Z', size: 222 }]
  });
  assert.equal(h.charts.length, 1);
  assert.deepEqual(Array.from(h.charts[0].data.datasets[0].data), [222]);
  assert.equal(h.charts[0].updateCalls, 0);
});

function accountWebsiteSetup() {
  const elements = new Map();
  const posts = [];
  const messages = [];
  const document = {};

  function makeElement(selector) {
    if (!elements.has(selector)) {
      const element = {
        selector,
        value: '',
        clickHandler: null,
        val(value) {
          if (arguments.length === 0) return this.value;
          this.value = value;
          return this;
        },
        on() {
          return this;
        },
        click(fn) {
          if (typeof fn === 'function') {
            element.clickHandler = fn;
          } else if (element.clickHandler) {
            element.clickHandler();
          }
          return element;
        },
        parent() {
          return element;
        },
        text() {
          return element;
        },
        remove() {
          return element;
        },
        dialog() {
          return element;
        }
      };
      elements.set(selector, element);
    }
    return elements.get(selector);
  }

  const $ = selector => {
    if (selector === document) return { ready() {} };
    if (selector && typeof selector === 'object') return selector;
    return makeElement(String(selector));
  };
  $.validator = {
    passwordStrengthMeter() {},
    addMethod() {}
  };
  $.post = (url, data, callback, dataType) => {
    const request = {
      url,
      data,
      callback: typeof data === 'function' ? data : callback,
      dataType,
      failHandler: null,
      fail(handler) {
        this.failHandler = handler;
        return this;
      }
    };
    posts.push(request);
    return request;
  };

  const context = vm.createContext({
    $,
    document,
    starexecRoot: '/starexec/',
    defaultPageSize: 10,
    getDataTablesDom: () => 'rt',
    log() {},
    addValidators() {},
    fnSolverPaginationHandler() {},
    fnBenchmarkPaginationHandler() {},
    parseReturnCode: code => !code || code.success !== false,
    showMessage: (...args) => messages.push(args),
    location: { reload() {} },
    window: { location: { replace() {} } }
  });
  vm.runInContext(readJs('edit/account.js'), context);
  context.userId = 42;
  context.attachWebsiteMonitor();
  return { el: makeElement, posts, messages };
}

test('account website validation accepts http and https URLs and rejects other schemes', () => {
  const h = accountWebsiteSetup();

  h.el('#website_name').val('Example');
  h.el('#website_url').val('https://example.org/docs');
  h.el('#addWebsite').click();
  assert.equal(h.posts.length, 1);
  assert.equal(h.posts[0].url, '/starexec/services/website/add/user/42');
  assert.equal(h.posts[0].data.url, 'https://example.org/docs');
  assert.deepEqual(h.messages, []);

  h.el('#website_url').val('http://example.org/docs');
  h.el('#addWebsite').click();
  assert.equal(h.posts.length, 2);
  assert.equal(h.posts[1].data.url, 'http://example.org/docs');
  assert.deepEqual(h.messages, []);

  h.el('#website_url').val('ftp://example.org/docs');
  h.el('#addWebsite').click();
  assert.equal(h.posts.length, 2);
  assert.equal(h.messages.length, 1);
  assert.equal(h.messages[0][0], 'error');
  assert.match(h.messages[0][1], /http:\/\/ or https:\/\//);
});

function benchmarksUploadSetup() {
  const requests = [];
  const alerts = [];
  const storage = new Map();
  const elements = new Map();
  const file = {
    name: 'bench.tgz',
    size: 8,
    lastModified: 1,
    slice(start, end) {
      return { start, end };
    }
  };
  const document = {
    getElementById(id) {
      if (id === 'uploadForm') return { id: 'uploadForm' };
      if (id === 'benchFile') return { files: [file] };
      return null;
    }
  };

  const selectorValues = new Map([
    ['input[name="space"]', '10'],
    ['input[name="upMethod"]:checked', 'UPLOAD'],
    ['#benchType', '1'],
    ['input[name="download"]:checked', 'false'],
    ['input[name="dependency"]:checked', 'false'],
    ['#radioLocal', '']
  ]);

  function makeElement(selector) {
    if (!elements.has(selector)) {
      let value = selectorValues.has(selector) ? selectorValues.get(selector) : '';
      const element = {
        selector,
        val(v) {
          if (arguments.length === 0) return value;
          value = v;
          return this;
        },
        is(sel) {
          return selector === '#radioLocal' && sel === ':checked';
        },
        remove() {
          return this;
        },
        text() {
          return this;
        },
        css() {
          return this;
        },
        toggle() {
          return this;
        },
        prop() {
          return this;
        },
        append() {
          return this;
        },
        off() {
          return this;
        },
        on() {
          return this;
        }
      };
      elements.set(selector, element);
    }
    return elements.get(selector);
  }

  const $ = selector => {
    if (typeof selector === 'function') return { ready() {} };
    if (selector === document) return { ready() {} };
    if (typeof selector === 'string') return makeElement(selector);
    return makeElement('#object');
  };
  $.ajax = options => {
    const request = {
      options,
      aborted: false,
      doneCallback: null,
      failCallback: null,
      done(fn) {
        this.doneCallback = fn;
        return this;
      },
      fail(fn) {
        this.failCallback = fn;
        return this;
      },
      abort() {
        this.aborted = true;
      },
      resolve(payload) {
        if (typeof this.doneCallback === 'function') {
          this.doneCallback(payload);
        }
      },
      reject(xhr, status) {
        if (typeof this.failCallback === 'function') {
          this.failCallback(xhr, status);
        }
      }
    };
    requests.push(request);
    return request;
  };

  const context = vm.createContext({
    $,
    document,
    starexecRoot: '/',
    log() {},
    localStorage: {
      getItem(key) {
        return storage.has(key) ? storage.get(key) : null;
      },
      setItem(key, value) {
        storage.set(key, String(value));
      },
      removeItem(key) {
        storage.delete(key);
      }
    },
    alert: (...args) => alerts.push(args.join(' ')),
    createDialog() {},
    destroyDialog() {},
    setTimeout: () => 1,
    clearTimeout: () => {},
    showMessage() {}
  });
  context.window = context;
  context.location = context.window.location = { href: '' };
  vm.runInContext(readJs('add/benchmarks.js'), context);
  return { context, requests, alerts, storage };
}

test('benchmarks upload Stop during session creation prevents persisting or starting the late session', () => {
  const h = benchmarksUploadSetup();
  const result = h.context.handleUploadClick({ preventDefault() {} });
  assert.equal(result, false);
  assert.equal(h.requests.length, 1);
  const createRequest = h.requests[0];
  assert.equal(createRequest.options.url, '/services/uploads/sessions');
  assert.equal(h.context.resumableUploadState.xhr, createRequest);

  h.context.stopResumableUpload();
  assert.equal(h.context.resumableUploadState.isStopped, true);
  assert.equal(createRequest.aborted, true);

  createRequest.resolve({
    success: true,
    id: 77,
    chunkSize: 4,
    totalChunks: 2,
    nextChunkIndex: 0,
    bytesReceived: 0,
    totalBytes: 8,
    status: 'UPLOADING',
    progressPercentage: 0
  });
  assert.equal(h.context.resumableUploadState.sessionId, null);
  assert.equal(h.storage.size, 0);
  assert.equal(h.requests.length, 1);
  assert.equal(h.alerts.filter(message => /Failed to start upload/.test(message)).length, 0);

  createRequest.reject({}, 'abort');
  assert.equal(h.requests.length, 1);
  assert.equal(h.alerts.filter(message => /Failed to start upload/.test(message)).length, 0);
});

test('benchmarks upload starts normally when session creation succeeds', () => {
  const h = benchmarksUploadSetup();
  h.context.handleUploadClick({ preventDefault() {} });
  assert.equal(h.requests.length, 1);
  h.requests[0].resolve({
    success: true,
    id: 5,
    chunkSize: 4,
    totalChunks: 2,
    nextChunkIndex: 0,
    bytesReceived: 0,
    totalBytes: 8,
    status: 'UPLOADING',
    progressPercentage: 0
  });
  assert.equal(h.context.resumableUploadState.sessionId, 5);
  assert.equal(h.storage.size, 1);
  assert.equal(h.requests.length, 2);
  assert.match(
    h.requests[1].options.url,
    /\/services\/uploads\/sessions\/5\/chunks\/0$/
  );
});

function spacesSetup() {
  const elements = new Map();
  const posts = [];
  const messages = [];
  const droppableCalls = [];
  const dragTableCalls = [];
  const location = { href: '' };

  function makeElement(selector) {
    if (!elements.has(selector)) {
      const element = {
        selector,
        clickHandlers: [],
        button() {
          return element;
        },
        click(fn) {
          if (typeof fn === 'function') {
            element.clickHandlers.push(fn);
          } else {
            element.clickHandlers.forEach(handler => handler.call(element));
          }
          return element;
        },
        off(event) {
          const parsed = splitEventName(event);
          if (parsed.name === 'click') {
            element.clickHandlers = [];
          }
          return element;
        },
        on(event, fn) {
          const parsed = splitEventName(event);
          if (parsed.name === 'click' && typeof fn === 'function') {
            element.clickHandlers.push(fn);
          }
          return element;
        },
        droppable(options) {
          if (selector === '#trashcan') {
            droppableCalls.push(options);
          }
          return element;
        },
        jstree() {
          return { refresh() {} };
        },
        text() {
          return element;
        },
        empty() {
          return element;
        },
        val() {
          return '';
        },
        attr() {
          return '';
        },
        prop() {
          return element;
        },
        show() {
          return element;
        },
        hide() {
          return element;
        }
      };
      elements.set(selector, element);
    }
    return elements.get(selector);
  }

  const document = {};
  const $ = selector => {
    if (typeof selector === 'function') return { ready() {} };
    if (selector === document) return { ready() {} };
    if (selector && typeof selector === 'object') return selector;
    return makeElement(String(selector));
  };
  $.post = (url, data, callback, dataType) => {
    const request = {
      url,
      data,
      callback,
      dataType,
      failHandler: null,
      alwaysHandler: null,
      doneHandler: null,
      fail(handler) {
        this.failHandler = handler;
        return this;
      },
      always(handler) {
        this.alwaysHandler = handler;
        return this;
      },
      done(handler) {
        this.doneHandler = handler;
        return this;
      }
    };
    posts.push(request);
    return request;
  };
  $.ajax = () => {
    throw new Error('unexpected ajax request');
  };

  const context = vm.createContext({
    $,
    document,
    starexecRoot: '/starexec/',
    window: { location },
    location,
    log() {},
    parseReturnCode: code => !code || code.success !== false,
    showMessage: (...args) => messages.push(args),
    setTimeout: () => 1,
    clearTimeout: () => {}
  });
  vm.runInContext(readJs('explore/spaces.js'), context);
  context.makeTableDraggable = table => dragTableCalls.push(table);
  context.getDragClone = () => {};
  return {
    context,
    posts,
    messages,
    droppableCalls,
    dragTableCalls,
    location,
    el: makeElement
  };
}

test('spaces subspace removal failure reports a user-visible error', () => {
  const h = spacesSetup();
  h.context.makeRemoveSubspacesPost([7], true);
  assert.equal(h.posts.length, 1);
  assert.equal(h.posts[0].url, '/starexec/services/remove/subspace');
  assert.equal(h.posts[0].data.recyclePrims, true);
  h.posts[0].failHandler();
  assert.equal(h.messages.length, 1);
  assert.equal(h.messages[0][0], 'error');
  assert.match(h.messages[0][1], /subspace/i);
  assert.equal(h.messages[0][2], 5000);
});

test('spaces explorer binds the trashcan handler and droppable target once across draws', () => {
  const h = spacesSetup();
  for (let i = 0; i < 5; i++) {
    h.context.initDraggable('#jobs');
  }
  assert.equal(h.dragTableCalls.length, 5);
  assert.equal(h.droppableCalls.length, 1);
  const trashcan = h.el('#trashcan');
  assert.equal(trashcan.clickHandlers.length, 1);
  trashcan.click();
  assert.equal(h.location.href, '/starexec/secure/details/recycleBin.jsp');
});
