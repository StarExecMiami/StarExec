const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const REPO_ROOT = path.resolve(__dirname, '..', '..');

test('freezePrimitives guards in add JSPs return immediately after SC_SERVICE_UNAVAILABLE', () => {
  const files = [
    'starexec-app/src/main/webapp/secure/add/solver.jsp',
    'starexec-app/src/main/webapp/secure/add/benchmarks.jsp',
    'starexec-app/src/main/webapp/secure/add/configuration.jsp',
  ];
  for (const rel of files) {
    const src = fs.readFileSync(path.join(REPO_ROOT, rel), 'utf8');
    const match = src.match(/if\s*\(\s*RESTHelpers\.freezePrimitives\(\)\s*\)\s*\{([\s\S]*?)\}/);
    assert.ok(match, `Expected freezePrimitives guard in ${rel}`);
    assert.ok(
      match[1].includes('SC_SERVICE_UNAVAILABLE') && /\breturn\s*;/.test(match[1]),
      `${rel} must return; after sendError(SC_SERVICE_UNAVAILABLE)`
    );
  }
});

test('spaces.js unbinds click before binding #showUpdateDialog and spaces.jsp uses /secure/edit/processBenchmarks.jsp', () => {
  const spacesJs = fs.readFileSync(
    path.join(REPO_ROOT, 'starexec-app/src/main/webapp/js/explore/spaces.js'),
    'utf8'
  );
  assert.ok(
    spacesJs.includes("$('#showUpdateDialog').off('click').on('click'"),
    'spaces.js must unbind previous click handlers before binding #showUpdateDialog'
  );

  const spacesJsp = fs.readFileSync(
    path.join(REPO_ROOT, 'starexec-app/src/main/webapp/secure/explore/spaces.jsp'),
    'utf8'
  );
  assert.ok(
    spacesJsp.includes('${starexecRoot}/secure/edit/processBenchmarks.jsp'),
    'spaces.jsp #processBenchmarks href must include /secure/'
  );
  assert.ok(
    !spacesJsp.includes('${starexecRoot}/edit/processBenchmarks.jsp'),
    'spaces.jsp must not contain broken /edit/processBenchmarks.jsp link'
  );
});
