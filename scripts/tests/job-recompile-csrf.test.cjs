'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const JOB_JS = path.resolve(
  __dirname,
  '../../starexec-app/src/main/webapp/js/details/job.js'
);

test('job.js triggers services/recompile via $.post (never $.get)', () => {
  const src = fs.readFileSync(JOB_JS, 'utf8');
  const idx = src.indexOf('services/recompile/');
  assert.notEqual(idx, -1, 'expected services/recompile/ call in js/details/job.js');

  const snippet = src.slice(Math.max(0, idx - 120), idx + 120);
  assert.match(snippet, /\$\.post\s*\(/, `expected $.post around services/recompile/, got:\n${snippet}`);
  assert.doesNotMatch(snippet, /\$\.get\s*\(/, `must not use $.get for state-mutating recompile:\n${snippet}`);
});
