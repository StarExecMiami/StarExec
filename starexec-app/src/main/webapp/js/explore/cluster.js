var jobPairTable;
var qid = 0; // ID of the selected queue, or the queue that owns the selected node
var selectedId = 0;  // ID of the selected primitive
var selectedNodeType = ""; // Node rel type of the selected primitive
var qIdForQueueGraph = null; // queue id used to select which queuegraph image is displayed; resolved dynamically
var detailRequestToken = 0; // monotonically increasing token identifying the latest details request

/**
 * StarExec QueueGraph Module
 * Handles periodic updates and display of the enqueued pairs graph.
 */
star.QueueGraph = (function($) {
    var config = {
        elementId: "#queuegraph",
        initialInterval: 5000,     // Start at 5s
        minInterval: 5000,         // Min: 5s
        maxInterval: 60000,        // Max: 60s (1 minute)
        backoffMultiplier: 1.5,
        idleThreshold: 3,
        chart: null,
        dataPoints: 24             // Default time window in hours
    };

    var state = {
        queueId: null,
        currentInterval: config.initialInterval,
        consecutiveEmpty: 0,
        timer: null,
        isUpdating: false,
        needsRefresh: false
    };

    function fetchData(queueId) {
        return $.ajax({
            url: starexecRoot + "services/cluster/queues/" + (queueId || state.queueId) + "/metrics/history",
            data: { windowHours: config.dataPoints }, // Pass the selected time window to the backend
            dataType: "json"
        });
    }

    function updateChart() {
        if (!state.queueId) return;
        if (state.isUpdating) {
            state.needsRefresh = true;
            return;
        }
        var requestedQueueId = state.queueId;
        state.isUpdating = true;
        state.needsRefresh = false;

        fetchData(requestedQueueId)
            .done(function(response) {
                if (requestedQueueId !== state.queueId) return;
                var hasData = response.data && response.data.length > 0;

                if (hasData) {
                    state.consecutiveEmpty = 0;
                    state.currentInterval = config.initialInterval;
                    renderChart(response.data);
                } else {
                    state.consecutiveEmpty++;
                    if (state.consecutiveEmpty > config.idleThreshold) {
                        // Backoff: increase interval
                        state.currentInterval = Math.min(
                            state.currentInterval * config.backoffMultiplier,
                            config.maxInterval
                        );
                    }
                }
            })
            .always(function() {
                state.isUpdating = false;
                if (state.needsRefresh || requestedQueueId !== state.queueId) {
                    state.needsRefresh = false;
                    updateChart();
                    return;
                }
                scheduleNext();
            });
    }

    function scheduleNext() {
        clearTimeout(state.timer);
        state.timer = setTimeout(updateChart, state.currentInterval);
    }

    function getAdaptivePointStyle(pointCount) {
        // Overplotting mitigation: decrease marker prominence as density increases.
        // Keep hover/hit targets usable for accessibility and discoverability.
        if (pointCount <= 60) {
            return { radius: 3, hoverRadius: 6, hitRadius: 3, borderWidth: 1 };
        }
        if (pointCount <= 180) {
            return { radius: 2, hoverRadius: 5, hitRadius: 3, borderWidth: 1 };
        }
        if (pointCount <= 400) {
            return { radius: 1, hoverRadius: 4, hitRadius: 2, borderWidth: 1 };
        }
        return { radius: 0, hoverRadius: 3, hitRadius: 2, borderWidth: 0 };
    }

    function renderChart(dataPoints) {
        var ctx = $(config.elementId)[0].getContext('2d');
        var labels = dataPoints.map(function(p) {
            return new Date(p.time).toLocaleTimeString();
        });
        var sizes = dataPoints.map(function(p) { return p.size; });
        var pointStyle = getAdaptivePointStyle(dataPoints.length);

        if (config.chart) {
            config.chart.data.labels = labels;
            var dataset = config.chart.data.datasets[0];
            dataset.data = sizes;
            dataset.pointRadius = pointStyle.radius;
            dataset.pointHoverRadius = pointStyle.hoverRadius;
            dataset.pointHitRadius = pointStyle.hitRadius;
            dataset.pointBorderWidth = pointStyle.borderWidth;
            config.chart.update('none'); // No animation for performance
        } else {
            // StarExec dark theme colors from _colors.scss
            var textColor = '#f8f8f8';
            var axisColor = '#999999';
            var gridColor = '#2d2d2d';
            var accentColor = '#fa621b'; // $accent-orange
            var accentFill = 'rgba(250, 98, 27, 0.2)';

            // Make the Chart background transparent so the dark container shows through
            Chart.defaults.backgroundColor = 'transparent';

            config.chart = new Chart(ctx, {
                type: 'line',
                data: {
                    labels: labels,
                    datasets: [{
                        label: 'Enqueued Pairs',
                        data: sizes,
                        borderColor: accentColor,
                        tension: 0.3,
                        fill: true,
                        backgroundColor: accentFill,
                        pointBackgroundColor: accentColor,
                        pointBorderColor: '#0a0a0a',
                        pointRadius: pointStyle.radius,
                        pointHoverRadius: pointStyle.hoverRadius,
                        pointHitRadius: pointStyle.hitRadius,
                        pointBorderWidth: pointStyle.borderWidth,
                        pointHoverBackgroundColor: '#fff'
                    }]
                },
                options: {
                    responsive: true,
                    maintainAspectRatio: false,
                    animation: { duration: 0 },
                    color: textColor,
                    layout: {
                        padding: 10
                    },
                    plugins: {
                        legend: { 
                            display: true,
                            labels: { color: textColor }
                        },
                        tooltip: { 
                            mode: 'index', 
                            intersect: false,
                            backgroundColor: 'rgba(31, 31, 31, 0.9)', // $foreground-color
                            titleColor: textColor,
                            bodyColor: textColor,
                            borderColor: gridColor,
                            borderWidth: 1
                        }
                    },
                    scales: {
                        x: {
                            display: true,
                            title: {
                                display: true,
                                text: 'Time',
                                color: axisColor
                            },
                            ticks: { 
                                maxTicksLimit: 10,
                                color: axisColor 
                            },
                            grid: {
                                color: gridColor,
                                drawBorder: false
                            }
                        },
                        y: {
                            display: true,
                            beginAtZero: true,
                            title: {
                                display: true,
                                text: 'Number of Enqueued Pairs',
                                color: axisColor
                            },
                            ticks: { 
                                color: axisColor 
                            },
                            grid: {
                                color: gridColor,
                                drawBorder: false
                            }
                        }
                    }
                }
            });
        }
    }

    return {
        init: function(queueId) {
            if (queueId) state.queueId = queueId;
            
            // Add event listener to static select menu
            $("#timeWindowSelect").off("change").on("change", function() {
                config.dataPoints = parseInt($(this).val());
                if (!state.queueId) return;
                state.currentInterval = config.initialInterval;
                clearTimeout(state.timer);
                updateChart();
            });
            
            if (state.queueId) {
                updateChart();
            }
        },
        setQueue: function(queueId) {
            if (!queueId) return;
            if (state.queueId !== queueId) {
                state.queueId = queueId;
                state.currentInterval = config.initialInterval;
                clearTimeout(state.timer);
                updateChart();
            }
        },
        refresh: function() {
            if (!state.queueId) return;
            state.currentInterval = config.initialInterval;
            updateChart();
        }
    };
})(jQuery);

// Compatibility function for existing calls
function updateQueueGraph() {
    star.QueueGraph.setQueue(qIdForQueueGraph);
}

// When the document is ready to be executed on
$(document).ready(function() {
    // Start the queue graph updates
    star.QueueGraph.init(qIdForQueueGraph);

	initDataTables();

	//Set up row click to send to pair details page
	$('#details tbody').on("click", "a", function(event) {
		event.stopPropagation();
	});

	$("#details tbody").on("click", "tr", function(event) {
		if (jobPairTable.DataTable().data().length > 0) {
			var pairId = $(this).find('input').val();
			var url = starexecRoot + "secure/details/pair.jsp?id=" + pairId;
			if (event.ctrlKey || event.metaKey) {
				window.open(url, "_blank").focus();
			} else {
				window.location.assign(url);
			}
		}
	});

	// Build left-hand side of page (cluster explorer)
	initClusterExplorer();
	loadQstatOutput();

	$("#refreshQstat")
	.button({
		icons: {
			primary: "ui-icon-refresh"
		}
	})
	.click(
		loadQstatOutput
	)
	;

	$("#refreshLoads")
	.button({
		icons: {
			primary: "ui-icon-refresh"
		}
	})
	.click(
		loadQueueLoads
	)
	;

	$("#qstatField").expandable(true);
	$("#loadsField").expandable(true);
	$("#detailField").expandable(true);

	setInterval(function() {
		if (selectedId) {
			jobPairTable.fnDraw(false);
		}
	}, 10000);
});

function findInitialQueueNode(tree) {
	var root = tree.get_node("#");
	var children = (root && Array.isArray(root.children)) ? root.children : [];
	var firstInactive = null;
	for (var i = 0; i < children.length; i++) {
		var node = tree.get_node(children[i]);
		if (!node || !node.data) {
			continue;
		}
		if (node.data.rel === "active_queue") {
			return node.id;
		}
		if (!firstInactive && node.data.rel === "inactive_queue") {
			firstInactive = node.id;
		}
	}
	return firstInactive;
}

function resolveActiveQueueId() {
	var $tree = $("#exploreList");
	var tree = ($tree && typeof $tree.jstree === "function") ? $tree.jstree(true) : null;
	if (!tree || typeof tree.get_node !== "function") {
		return null;
	}
	var initialNodeId = findInitialQueueNode(tree);
	if (!initialNodeId) {
		return null;
	}
	var node = tree.get_node(initialNodeId);
	return (node && node.data && node.data.id) ? node.data.id : null;
}

function initClusterExplorer() {
	star.mountTree($("#exploreList").on("ready.jstree refresh.jstree", addNodeCountsToTree),
		starexecRoot + "services/cluster/queues", {
			rootId: -1,
			queues: true,
			stateKey: "cluster",
			ready: function(tree) {
				var selected = tree.get_selected();
				if (!selected.length) {
					var initialQueueId = findInitialQueueNode(tree);
					if (initialQueueId) {
						star.selectTreeNode(tree, initialQueueId);
					}
				} else {
					var selectedNode = tree.get_node(selected[0]);
					if (selectedNode && selectedNode.data) {
						var parent = tree.get_node(selectedNode.parent);
						var parentId = parent && parent.data ? parent.data.id : null;
						getDetails(selectedNode.data.id, selectedNode.data.rel, parentId);
						qIdForQueueGraph = parentId || selectedNode.data.id;
						updateQueueGraph();
					}
				}
			},
			select: function(node, tree) {
				var parent = tree.get_node(node.parent);
				var parentId = parent && parent.data ? parent.data.id : null;
				getDetails(node.data.id, node.data.rel, parentId);
				qIdForQueueGraph = parentId || node.data.id;
				updateQueueGraph();
			}
		});
}

function initDataTables() {
	jobPairTable = $('#details').dataTable(new star.DataTableConfig({
		"bServerSide": true,
		"bFilter": false,
		"sAjaxSource": starexecRoot + "services/cluster/",
		"fnServerData": fnPaginationHandler,
		"language": { "emptyTable": "No job pairs in this queue or on this node." },
		"columns": [
			{
				"title": "Created",
				"width": "12.5%"
			},
			{
				"title": "Job",
				"width": "12.5%"
			},
			{
				"title": "User",
				"width": "12.5%"
			},
			{
				"title": "Benchmark",
				"width": "25%"
			},
			{
				"title": "Solver",
				"width": "12.5%"
			},
			{
				"title": "Config",
				"width": "12.5%"
			},
			{
				"title": "Path",
				"width": "12.5%"
			},
		]
	}));

	var formatName = function(row, type, val) {
		return star.format.jobLink(val);
	};

	var formatComplete = function(row, type, val) {
		return star.format.heatcolor((val["totalPairs"] - val["pendingPairs"]) * 100 / val["totalPairs"]);
	};

	var formatPending = function(row, type, val) {
		return val["pendingPairs"];
	};

	var formatUser = function(row, type, val) {
		return star.format.userLink(val["user"]);
	};

	var formatTime = function(row, type, val) {
		return star.format.timestamp(val["created"]);
	};

	var $jobs = $("#jobs");
	$jobs.dataTable(new star.DataTableConfig({
		"sServerMethod": "GET",
		"bServerSide": false,
		"bFilter": false,
		"language": { "emptyTable": "No running jobs in this queue." },
		"order": [
			[4, "desc"],
			[0, "asc"]
		],
		"columns": [
			{
				"title": "Job",
				"className": "dt-left",
				"render": formatName
			},
			{
				"title": "User",
				"render": formatUser
			},
			{
				"title": "Pending",
				"render": formatPending,
				"className": "dt-right",
				"width": "80px"
			},
			{
				"title": "Status",
				"render": formatComplete,
				"width": "60px"
			},
			{
				"title": "Created",
				"className": "dt-right",
				"width": "8em",
				"render": formatTime
			},
		]
	}));
}

function fnPaginationHandler(sSource, aoData, fnCallback) {
	var id = selectedId || resolveActiveQueueId();
	if (!id) {
		if (typeof fnCallback === 'function') {
			var echo = 0;
			if (Array.isArray(aoData)) {
				for (var i = 0; i < aoData.length; i++) {
					if (aoData[i] && aoData[i].name === 'sEcho') {
						echo = aoData[i].value;
						break;
					}
				}
			}
			fnCallback({ sEcho: echo, iTotalRecords: 0, iTotalDisplayRecords: 0, aaData: [] });
		}
		return;
	}

	//In case the paginate happens before type is set
	if (typeof type == 'undefined') {
		window['type'] = 'queues';
	}
	//we have no pagination for inactive queues
	$.get(
		sSource + window['type'] + "/" + id + "/pagination",
		aoData,
		function(nextDataTablePage) {
			s = parseReturnCode(nextDataTablePage);
			if (s) {
				fnCallback(nextDataTablePage);
			}
		},
		"json"
	).fail(function() {
		showMessage('error', "Internal error populating table", 5000);
	});
}

/**
 * Populates the node details panel with information on the given node
 */
function getDetails(id, type, parentId) {
	var url = '';
	selectedId = id;
	selectedNodeType = type || '';
	var requestToken = ++detailRequestToken;
	jobPairTable.fnClearTable();	//immediately get rid of the current data, which makes it look more responsive
	//get the queue, not that the global is set later so we can't use it
	if (!(id === undefined)) {
		$.get(starexecRoot + "services/queue/" + id + "/getDesc").done(
			function(data) {
				if (requestToken !== detailRequestToken) {
					return;
				}
				if (data === undefined) {
					$("#queueDescriptionText").text("")
				}
				else {
					$("#queueDescriptionText").text(data);
				}

			}
		).fail(function () {
			if (requestToken !== detailRequestToken) {
				return;
			}
			$("#queueDescriptionText").text("There was an error fetching the description")
		});
	} 
	
	
	if (type == 'active_queue' || type == 'inactive_queue') {
		var $jobs = $("#jobs");
		$("#clusterExpd").html("<span class='list-count'></span> Enqueued Job Pairs <span>(+)</span>");
		$("#jobsContainer").show();
		url = starexecRoot + "services/cluster/queues/details/" + id;
		qid = id;
		$jobs.dataTable()
		.api()
		.ajax
		.url(starexecRoot + "services/cluster/queues/jobs/" + id)
		.load();
		window['type'] = 'queues';
		if (star.JobTableRefresh === undefined) {
			star.JobTableRefresh = window.setInterval(function() {
				$jobs.DataTable().ajax.reload(null, false);
			}, 10000);
		}
		$("#detailField .expdContainer").css("display", "none");
		$("#descriptionContainer").show();
	} else if (type == 'enabled_node' || type == 'disabled_node') {
		$("#clusterExpd").html("<span class='list-count'></span> Running Job Pairs");
		$("#jobsContainer").hide();
		url = starexecRoot + "services/cluster/nodes/details/" + id;
		qid = parentId;
		window['type'] = 'nodes';
		if (star.JobTableRefresh !== undefined) {
			window.clearInterval(star.JobTableRefresh);
			delete star.JobTableRefresh;
		}
		$("#detailField .expdContainer").css("display", "block");
		//hide the queue desc
		$("#descriptionContainer").hide();
	} else {
		showMessage('error', "Invalid node type", 5000);
		return;
	}
	loadQueueLoads(qid, requestToken);

	$('#loader').show();	

	jobPairTable.fnDraw();
	$.get(
		url,
		function(data) {
			populateAttributes(data, requestToken);
		},
		"json"
	).fail(function() {
		if (requestToken !== detailRequestToken) {
			return;
		}
		$('#loader').hide();
		showMessage('error', "Internal error getting node details", 5000);
	});
}

function loadQstatOutput() {
	$.get(
		starexecRoot + "services/cluster/qstat",
		{},
		function(data) {
			$("#qstatOutput").val(data);
		},
		"text"
	).fail(function() {
		showMessage('error', "Internal error loading queue status", 5000);
	});
}

function loadQueueLoads(queueId, requestToken) {
	var requestedQid = (typeof queueId === 'number' || typeof queueId === 'string') ? queueId : qid;
	if (!requestedQid) {
		return;
	}
	if (typeof requestToken === 'undefined') {
		requestToken = detailRequestToken;
	}
	if (requestToken !== detailRequestToken || String(requestedQid) !== String(qid)) {
		return;
	}
	if (selectedNodeType === "inactive_queue") {
		$("#loadOutput").val("Queue is inactive (no active load data).");
		return;
	}
	$.get(
		starexecRoot + "services/cluster/loads/" + requestedQid,
		{},
		function(data) {
			if (requestToken !== detailRequestToken || String(requestedQid) !== String(qid)) {
				return;
			}
			$("#loadOutput").val(data);
		},
		"text"
	).fail(function(jqXHR) {
		if (requestToken !== detailRequestToken || String(requestedQid) !== String(qid)) {
			return;
		}
		if (jqXHR && jqXHR.status === 404) {
			$("#loadOutput").val("Queue load data is not available for this queue.");
			return;
		}
		showMessage('error', "Internal error loading queue loads", 5000);
	});
}

/**
 * Takes in a json  response and populates the details panel with information
 * @param jsonData the json data to populate the details page with
 */
function populateAttributes(jsonData, requestToken) {
	if (typeof requestToken !== 'undefined' && requestToken !== detailRequestToken) {
		return;
	}
	// Populate node details
	$('#workerName').text(jsonData.name.split('.')[0]);
	$('#queueID').text("id = " + selectedId);

	if (jsonData.cpuTimeout != null) {
		//We're dealing with a queue
		$('#activeStatus').hide();

	} else {
		//It is a node
		$('#activeStatus').show();

		if (jsonData.status == 'ACTIVE') {
			$('#activeStatus').text('[ACTIVE]');
			$('#activeStatus').css('color', '#008d03');
		} else {
			$('#activeStatus').text('[INACTIVE]');
			$('#activeStatus').css('color', '#ae0000');
		}
	}

	// Done loading, hide the loader
	$('#loader').hide();
}
