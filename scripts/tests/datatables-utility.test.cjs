const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const root = path.resolve(__dirname, '../..');
const webapp = path.join(root, 'starexec-app/src/main/webapp');
const source = fs.readFileSync(path.join(webapp, 'js/util/datatablesUtility.js'), 'utf8');

// Both DataTables builds the pages load: the vendored 1.13 file and the 2.x copy that
// Maven takes from node_modules (installed by the same `mvn test` run CI does first).
const bundled = {
    '1.13': path.join(webapp, 'js/lib/jquery.dataTables.min.js'),
    '2.x': path.join(root, 'node_modules/datatables.net/js/dataTables.min.js'),
};

// A table with a search box whose handlers can be inspected, behind a stand-in for
// the parts of the DataTables API the helpers use. `modern` adds processing(), which
// only DataTables 2.x has.
function setup({modern}) {
    const timers = new Map();
    let nextTimer = 1;
    const table = {search: '', draws: [], processing: []};
    const input = {value: '', handlers: []};
    for (const type of ['keyup', 'search', 'input', 'paste', 'cut', 'keypress', 'mouseup']) {
        input.handlers.push({type, ns: 'DT', fn() { table.draws.push('datatables:' + type); }});
    }
    const parse = spec => spec.split(' ').map(token => {
        const [type, ns] = token.split('.');
        return {type, ns};
    });
    const box = {
        off(spec) {
            for (const {type, ns} of parse(spec)) {
                input.handlers = input.handlers.filter(h => !((!type || h.type === type) && (!ns || h.ns === ns)));
            }
            return box;
        },
        on(spec, fn) {
            for (const {type, ns} of parse(spec)) input.handlers.push({type, ns, fn});
            return box;
        },
    };
    const settings = {};
    function Api() { this.context = [settings]; }
    Api.prototype.iterator = function(kind, fn) {
        assert.equal(kind, 'table');
        this.context.forEach((s, i) => fn.call(this, s, i));
        return this;
    };
    Api.prototype.table = () => ({container: () => 'container'});
    Api.prototype.search = function(text) {
        if (text === undefined) return table.search;
        table.search = text;
        return this;
    };
    Api.prototype.draw = function() { table.draws.push(table.search); return this; };
    Api.prototype.settings = function() { return {each: fn => this.context.forEach(fn)}; };
    if (modern) Api.prototype.processing = function(on) { table.processing.push(['api', on]); return this; };

    const $ = selector => {
        assert.equal(selector, 'container');
        return {find(sel) { assert.equal(sel, 'input[type="search"]'); return box; }};
    };
    $.fn = {dataTable: {Api, ext: {internal: {_fnProcessingDisplay(s, on) {
        assert.equal(s, settings);
        table.processing.push(['internal', on]);
    }}}}};
    const context = {
        $,
        setTimeout(fn, ms) { const id = nextTimer++; timers.set(id, {fn, ms}); return id; },
        clearTimeout(id) { timers.delete(id); },
    };
    vm.createContext(context);
    vm.runInContext(source, context);

    const fire = (type, value) => {
        input.value = value;
        for (const h of input.handlers.filter(h => h.type === type)) h.fn.call(input);
    };
    const type = text => { for (let i = 1; i <= text.length; i++) fire('input', text.slice(0, i)); };
    const elapse = () => { const pending = [...timers.values()]; timers.clear(); pending.forEach(t => t.fn()); };
    return {context, table, input, timers, fire, type, elapse};
}

for (const [version, file] of Object.entries(bundled)) {
    test(`search-box events match what DataTables ${version} binds`, () => {
        const build = fs.readFileSync(file, 'utf8');
        const {context} = setup({modern: false});
        const events = vm.runInContext('DATATABLE_SEARCH_EVENTS', context);
        assert.ok(build.includes(`.on("${events}"`), `${version} no longer binds "${events}"`);
    });
}

test('typing a word sends one search, for the final text, after the delay', () => {
    const h = setup({modern: true});
    h.context.filterOnDoneTyping({});
    h.type('fixture');
    assert.deepEqual(h.table.draws, []);
    assert.equal(h.timers.size, 1);
    assert.equal([...h.timers.values()][0].ms, 400);
    h.elapse();
    assert.deepEqual(h.table.draws, ['fixture']);
});

test('DataTables keeps only its Enter and clear-button handlers', () => {
    const h = setup({modern: true});
    h.context.filterOnDoneTyping({});
    const ownHandlers = h.input.handlers.filter(x => x.ns === 'DT').map(x => x.type).sort();
    assert.deepEqual(ownHandlers, ['keypress', 'mouseup']);
    h.fire('keyup', 'x');
    h.fire('paste', 'x');
    h.elapse();
    assert.deepEqual(h.table.draws, []);
});

test('clearing the box searches for the empty string; an unchanged box sends nothing', () => {
    const h = setup({modern: true});
    h.context.filterOnDoneTyping({});
    h.type('ab');
    h.elapse();
    h.fire('search', 'ab');
    h.elapse();
    h.fire('input', '');
    h.elapse();
    assert.deepEqual(h.table.draws, ['ab', '']);
});

test('calling it twice binds one handler and honours a custom delay', () => {
    const h = setup({modern: true});
    h.context.filterOnDoneTyping({});
    h.context.filterOnDoneTyping({}, 50);
    assert.equal(h.input.handlers.filter(x => x.type === 'input').length, 1);
    h.type('q');
    assert.equal([...h.timers.values()][0].ms, 50);
    h.elapse();
    assert.deepEqual(h.table.draws, ['q']);
});

test('processing indicator uses processing() on DataTables 2.x', () => {
    const h = setup({modern: true});
    h.context.setProcessingIndicator({}, true);
    h.context.setProcessingIndicator({}, false);
    h.context.setProcessingIndicator({});
    assert.deepEqual(h.table.processing, [['api', true], ['api', false], ['api', true]]);
});

test('processing indicator falls back to the internal helper on DataTables 1.13', () => {
    const h = setup({modern: false});
    h.context.setProcessingIndicator({}, true);
    h.context.setProcessingIndicator({}, 0);
    h.context.setProcessingIndicator({});
    assert.deepEqual(h.table.processing, [['internal', true], ['internal', false], ['internal', true]]);
});

test('no page script uses the removed legacy plugins', () => {
    const legacy = /\b(addFilterOnDoneTyping|addProcessingIndicator|fnFilterOnDoneTyping|fnProcessingIndicator)\b/;
    const offenders = [];
    const walk = dir => {
        for (const entry of fs.readdirSync(dir, {withFileTypes: true})) {
            const full = path.join(dir, entry.name);
            if (entry.isDirectory()) {
                if (entry.name !== 'lib') walk(full);
            } else if (/\.(js|jsp|tag)$/.test(entry.name) && legacy.test(fs.readFileSync(full, 'utf8'))) {
                offenders.push(path.relative(webapp, full));
            }
        }
    };
    walk(webapp);
    assert.deepEqual(offenders, []);
});
