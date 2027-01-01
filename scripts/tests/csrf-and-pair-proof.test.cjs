const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const REPO_ROOT = path.resolve(__dirname, '..', '..');
const MASTER_JS = fs.readFileSync(
  path.join(REPO_ROOT, 'starexec-app/src/main/webapp/js/master.js'),
  'utf8'
);
const PAIR_JSP = fs.readFileSync(
  path.join(REPO_ROOT, 'starexec-app/src/main/webapp/secure/details/pair.jsp'),
  'utf8'
);

function loadCsrfInjector(csrfToken = 'secret-session-token-123') {
  let submitListener = null;
  const ajaxConfigs = [];

  function makeJQueryWrapper(el) {
    return {
      attr(name, val) {
        if (val === undefined) {
          return el.attrs[name];
        }
        el.attrs[name] = val;
        return this;
      },
      find(selector) {
        if (selector === 'input[name="csrfToken"]') {
          const matches = el.children.filter(
            (c) => c.tag === 'input' && c.attrs.name === 'csrfToken'
          );
          return { length: matches.length };
        }
        return { length: 0 };
      },
      append(child) {
        el.children.push(child);
        return this;
      },
    };
  }

  function $(arg, props) {
    if (typeof arg === 'string') {
      if (arg === 'meta[name="csrf-token"]') {
        return { attr: () => csrfToken };
      }
      if (arg === 'meta[name="csrf-header"]') {
        return { attr: () => 'X-CSRF-Token' };
      }
      if (arg === '<input>') {
        return { tag: 'input', attrs: Object.assign({}, props) };
      }
      return { length: 0, attr: () => undefined };
    }
    if (arg && typeof arg === 'object' && arg.tagName === 'FORM') {
      return makeJQueryWrapper(arg);
    }
    return { ready() {} };
  }
  $.ajaxSetup = (cfg) => ajaxConfigs.push(cfg);

  const iifeEnd = MASTER_JS.indexOf('/**\n * Contains javascript relevant');
  assert.ok(iifeEnd > 0, 'Expected CSRF IIFE in master.js');
  const csrfScript = MASTER_JS.slice(0, iifeEnd);

  const ctx = {
    $,
    URL,
    encodeURIComponent,
    window: {
      location: {
        origin: 'https://starexec.acorn.miami.edu',
        href: 'https://starexec.acorn.miami.edu/starexec/secure/details/pair.jsp?id=1',
      },
    },
    document: {
      addEventListener(event, fn) {
        if (event === 'submit') {
          submitListener = fn;
        }
      },
    },
  };
  vm.runInNewContext(csrfScript, ctx);
  assert.equal(typeof submitListener, 'function');
  return { submitListener };
}

test('master.js does not leak csrfToken into cross-origin multipart or urlencoded forms', () => {
  const { submitListener } = loadCsrfInjector('super-secret-csrf');

  const crossOriginMultipart = {
    tagName: 'FORM',
    attrs: {
      action: 'http://www.tptp.org/cgi-bin/SystemOnTPTPFormReply',
      enctype: 'multipart/form-data',
    },
    children: [],
  };
  submitListener({ target: crossOriginMultipart });
  assert.equal(
    crossOriginMultipart.attrs.action,
    'http://www.tptp.org/cgi-bin/SystemOnTPTPFormReply'
  );
  assert.equal(crossOriginMultipart.children.length, 0);

  const crossOriginUrlEncoded = {
    tagName: 'FORM',
    attrs: {
      action: 'https://evil.example/collect',
      enctype: 'application/x-www-form-urlencoded',
    },
    children: [],
  };
  submitListener({ target: crossOriginUrlEncoded });
  assert.equal(crossOriginUrlEncoded.children.length, 0);

  const protocolRelativeCrossOrigin = {
    tagName: 'FORM',
    attrs: {
      action: '//evil.example/upload',
      enctype: 'multipart/form-data',
    },
    children: [],
  };
  submitListener({ target: protocolRelativeCrossOrigin });
  assert.equal(protocolRelativeCrossOrigin.attrs.action, '//evil.example/upload');
});

test('master.js still injects csrfToken into same-origin relative and absolute forms', () => {
  const { submitListener } = loadCsrfInjector('same-origin-token');

  const sameOriginMultipart = {
    tagName: 'FORM',
    attrs: {
      action: '/starexec/secure/upload/solvers',
      enctype: 'multipart/form-data',
    },
    children: [],
  };
  submitListener({ target: sameOriginMultipart });
  assert.equal(
    sameOriginMultipart.attrs.action,
    '/starexec/secure/upload/solvers?csrfToken=same-origin-token'
  );

  const sameOriginAbsolute = {
    tagName: 'FORM',
    attrs: {
      action: 'https://starexec.acorn.miami.edu/starexec/secure/add/job',
      enctype: 'application/x-www-form-urlencoded',
    },
    children: [],
  };
  submitListener({ target: sameOriginAbsolute });
  assert.equal(sameOriginAbsolute.children.length, 1);
  assert.equal(sameOriginAbsolute.children[0].attrs.name, 'csrfToken');
  assert.equal(sameOriginAbsolute.children[0].attrs.value, 'same-origin-token');
});

test('pair.jsp findProof works with both timestamped and tabless stdout and submitProofToGDV avoids innerHTML XSS', () => {
  const fnStart = PAIR_JSP.indexOf('function findProof(output)');
  const fnEnd = PAIR_JSP.indexOf('// Fetch the complete output from this job pair.');
  assert.ok(fnStart > 0 && fnEnd > fnStart, 'Expected proof helpers in pair.jsp');
  const scriptBlock = PAIR_JSP.slice(fnStart, fnEnd);

  assert.ok(
    !scriptBlock.includes('.innerHTML'),
    'submitProofToGDV must build elements via DOM APIs without innerHTML'
  );

  const createdForms = [];
  let clicked = false;
  function makeElement(tag) {
    const el = {
      tag,
      attrs: {},
      children: [],
      setAttribute(k, v) {
        this.attrs[k] = v;
      },
      appendChild(child) {
        this.children.push(child);
        return child;
      },
      click() {
        clicked = true;
      },
      submit() {},
    };
    return el;
  }

  const ctx = {
    window: {},
    benchmarkContents: ['fof(ax, axiom, p).'],
    document: {
      createElement: makeElement,
      body: {
        appendChild(form) {
          createdForms.push(form);
        },
      },
    },
  };
  vm.runInNewContext(scriptBlock, ctx);

  const tablessStdout = [
    '% SZS status Theorem for bench',
    '% SZS output start Proof for bench',
    'cnf(c1, plain, p, inference(taut, [], [])).',
    '% SZS output end Proof for bench',
  ].join('\n');
  assert.equal(
    ctx.findProof(tablessStdout),
    'cnf(c1, plain, p, inference(taut, [], [])).'
  );

  const timestampedStdout = [
    '0.01/0.02\t% SZS status Unsatisfiable for bench',
    '0.02/0.03\t% SZS output start CNFRefutation',
    '0.03/0.04\tcnf(c2,\tplain, $false).',
    '0.04/0.05\t% SZS output end CNFRefutation',
  ].join('\n');
  assert.equal(ctx.findProof(timestampedStdout), 'cnf(c2,\tplain, $false).');

  const missingBounds = '% SZS status Theorem for bench\nno markers here\n';
  assert.equal(ctx.findProof(missingBounds), null);

  const xssProof = '</textarea><img src=x onerror=alert(1)>';
  ctx.submitProofToGDV(xssProof);
  assert.equal(clicked, true);
  assert.equal(createdForms.length, 1);
  const textarea = createdForms[0].children.find((c) => c.tag === 'textarea');
  assert.ok(textarea, 'Expected textarea child in GDV form');
  assert.equal(textarea.name, 'FORMULAEProblem');
  assert.ok(textarea.value.includes(xssProof));
});

test('pair.jsp submits IDV and GDV proofs over HTTPS', () => {
  assert.ok(PAIR_JSP.includes('form.action = "https://tptp.org/idv/idv"'));
  assert.ok(PAIR_JSP.includes('form.action = "https://www.tptp.org/cgi-bin/SystemOnTPTPFormReply"'));
  assert.doesNotMatch(PAIR_JSP, /form\.action\s*=\s*["']http:\/\//);
});
