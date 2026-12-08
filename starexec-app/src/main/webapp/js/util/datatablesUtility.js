/**
 * For a given dataTable, this extracts the id's of the rows that have been
 * selected by the user
 *
 * @param dataTable the particular dataTable to extract the id's from
 * @returns {Array} list of id values for the selected rows
 * @author Todd Elvers
 */
function getSelectedRows(dataTable) {
	var idArray = [];
	var rows = $(dataTable).children('tbody').children('tr.row_selected');
	$.each(rows, function(i, row) {
		idArray.push($(this).children('td:first').children('input').val());
	});
	return idArray;
}

/**
 * Wraps whatever a page holds for a table (a table element, a jQuery object
 * from $(...).dataTable(), or a DataTables API instance) in the DataTables API.
 * The API used below exists in both DataTables 1.13 and 2.x.
 */
function dataTableApi(table) {
	return new $.fn.dataTable.Api(table);
}

// The search-box events DataTables 1.13 and 2.x both listen to. Enter (keypress)
// and the clear button (mouseup) keep their own DataTables handlers.
var DATATABLE_SEARCH_EVENTS = 'keyup.DT search.DT input.DT paste.DT cut.DT';

/**
 * Makes a table search only once the user has stopped typing for `delayMs`
 * (400 by default), instead of on every keystroke.
 *
 * DataTables throttles server-side searches rather than debouncing them, so
 * typing a word sends the first letter at once and then the full word, often
 * twice. Replacing its search-box handlers sends one search, for the final
 * text.
 *
 * @param table a table element, jQuery object or DataTables API instance
 * @param delayMs quiet time before searching, in milliseconds
 */
function filterOnDoneTyping(table, delayMs) {
	var wait = typeof delayMs === 'number' ? delayMs : 400;
	// iterator() rather than tables().every(): DataTables 1.13 has no every() for tables.
	dataTableApi(table).iterator('table', function(settings) {
		var api = new $.fn.dataTable.Api(settings);
		var input = $(api.table().container()).find('input[type="search"]');
		var timer = null;
		input.off(DATATABLE_SEARCH_EVENTS)
		.off('.starexecDoneTyping')
		.on('input.starexecDoneTyping search.starexecDoneTyping', function() {
			var text = this.value;
			clearTimeout(timer);
			timer = setTimeout(function() {
				if (api.search() !== text) {
					api.search(text).draw();
				}
			}, wait);
		});
	});
}

/**
 * Shows or hides a table's "processing" indicator by hand, for pages that
 * load the table's data themselves.
 *
 * @param table a table element, jQuery object or DataTables API instance
 * @param onoff true to show the indicator (the default), false to hide it
 */
function setProcessingIndicator(table, onoff) {
	var show = typeof onoff === 'undefined' ? true : !!onoff;
	var api = dataTableApi(table);
	if (typeof api.processing === 'function') {
		// DataTables 2.x
		api.processing(show);
		return;
	}
	// DataTables 1.13 has no processing() API; use its internal helper.
	var display = $.fn.dataTable.ext.internal._fnProcessingDisplay;
	api.settings().each(function(settings) {
		display(settings, show);
	});
}
