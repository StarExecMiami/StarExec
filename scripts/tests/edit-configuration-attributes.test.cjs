const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const jsp = fs.readFileSync(
    path.join(__dirname, '../../starexec-app/src/main/webapp/secure/edit/configuration.jsp'), 'utf8');

// Names EL resolves without the page setting them: the fn: taglib prefix and the attribute
// the star:template tag sets for every page.
const PROVIDED = new Set(['fn', 'starexecRoot']);

test('every request attribute the edit configuration page reads is one its scriptlet sets', () => {
    const read = new Set([...jsp.matchAll(/\$\{\s*(?:fn:\w+\(\s*)?([A-Za-z_]\w*)/g)].map(m => m[1]));
    const set = new Set([...jsp.matchAll(/request\.setAttribute\(\s*"([^"]+)"/g)].map(m => m[1]));
    const missing = [...read].filter(name => !PROVIDED.has(name) && !set.has(name)).sort();
    assert.deepEqual(missing, []);
});

test('the name and description fields read the configuration attribute', () => {
    assert.match(jsp, /value="\$\{fn:escapeXml\(config\.name\)\}"/);
    assert.match(jsp, />\$\{config\.description\}<\/textarea>/);
    assert.match(jsp, /request\.setAttribute\("config", con\)/);
});
