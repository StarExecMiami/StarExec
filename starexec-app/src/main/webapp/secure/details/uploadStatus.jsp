<%@page import="org.starexec.data.database.Uploads" %>
<%@page import="org.starexec.data.database.UploadJobQueue" %>
<%@page import="org.starexec.data.security.BenchmarkSecurity" %>
<%@page import="org.starexec.data.security.UploadJobSecurity" %>
<%@page import="org.starexec.data.to.Benchmark" %>
<%@page import="org.starexec.data.to.UploadJob" %>
<%@page contentType="text/html" pageEncoding="UTF-8"
        import="org.starexec.data.to.BenchmarkUploadStatus,org.starexec.util.SessionUtil, java.util.List, java.util.Optional" %>
<%@taglib prefix="star" tagdir="/WEB-INF/tags" %>
<%@taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
<%@taglib prefix="fmt" uri="http://java.sun.com/jsp/jstl/fmt" %>
<%
	int userId = SessionUtil.getUserId(request);
	String idParam = request.getParameter("id");
	
	// Default: assume legacy system
	boolean isNewSystem = false;
	UploadJob newJob = null;
	BenchmarkUploadStatus oldStatus = null;
	List<Benchmark> badBenches = null;
	
	try {
		if (idParam == null || idParam.isEmpty()) {
			response.sendError(HttpServletResponse.SC_BAD_REQUEST, "No upload ID provided");
			return;
		}
		
		// Server-side routing: Try new system first, then fall back to old
		long jobId = Long.parseLong(idParam);
		
		// Check if user can access this job
		if (UploadJobSecurity.canUserSeeUploadJob(jobId, userId)) {
			Optional<UploadJob> jobOpt = UploadJobQueue.getJob(jobId);
			if (jobOpt.isPresent()) {
				newJob = jobOpt.get();
				isNewSystem = true;
			}
		}
		
		// Fall back to old system if not found in new
		if (!isNewSystem) {
			int statusId = (int) jobId;
			if (BenchmarkSecurity.canUserSeeBenchmarkStatus(statusId, userId)) {
				oldStatus = Uploads.getBenchmarkStatus(statusId);
				badBenches = Uploads.getFailedBenches(statusId);
			}
		}
		
		// If neither system has the job, return 404
		if (newJob == null && oldStatus == null) {
			response.sendError(HttpServletResponse.SC_NOT_FOUND, "Upload Status does not exist or is restricted");
			return;
		}
		
		// Set request attributes for the view
		if (isNewSystem) {
			request.setAttribute("newJob", newJob);
		} else {
			request.setAttribute("status", oldStatus);
			request.setAttribute("badBenches", badBenches);
			if (!oldStatus.isEverythingComplete()) {
				response.setIntHeader("Refresh", 10);
			}
		}
		
		request.setAttribute("isNewSystem", isNewSystem);

		// Space id for "back" link: new system has getSpaceId(), legacy has getSpaceId()
		Integer returnSpaceId = null;
		if (isNewSystem && newJob != null) {
			returnSpaceId = newJob.getSpaceId();
		} else if (oldStatus != null) {
			returnSpaceId = oldStatus.getSpaceId();
		}
		request.setAttribute("returnSpaceId", returnSpaceId);

	} catch (NumberFormatException nfe) {
		response.sendError(HttpServletResponse.SC_BAD_REQUEST, "The given upload status id was in an invalid format");
		return;
	} catch (Exception e) {
		response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, e.getMessage());
		return;
	}
%>

<star:template title="Upload Status"
               js="common/delaySpinner, details/shared, lib/jquery.dataTables.min"
               css="details/shared, common/table, details/uploadStatus">
	


	<%-- NEW SYSTEM: Modern async UI with JavaScript polling --%>
	<c:if test="${isNewSystem}">
		<script type="text/javascript">
			var uploadJobId = ${newJob.id};
			var pollInterval = null;
			var pollIntervalMs = 5000;
			var minPollIntervalMs = 5000;
			var maxPollIntervalMs = 30000;
			var lastProcessed = -1;
			var lastPollKey = null;
			var lastPhase = null;
			var actionInFlight = false;
			
			class VelocityTracker {
				constructor(windowSize = 5) {
					this.windowSize = windowSize;
					this.dataPoints = []; // Array of { timestamp, value }
				}

				reset() {
					this.dataPoints = [];
				}

				addDataPoint(value, timestampMs = Date.now()) {
					this.dataPoints.push({ value: value, time: timestampMs });
					
					if (this.dataPoints.length > this.windowSize) {
						this.dataPoints.shift();
					}
				}

				getVelocity() {
					if (this.dataPoints.length < 2) {
						return null; // Not enough data to establish a derivative
					}

					const oldest = this.dataPoints[0];
					const newest = this.dataPoints[this.dataPoints.length - 1];
					
					const deltaTimeSec = (newest.time - oldest.time) / 1000;
					const deltaValue = newest.value - oldest.value;

					if (deltaTimeSec <= 0) return 0.00;

					return Math.max(0, (deltaValue / deltaTimeSec));
				}
			}

			var velocityTracker = new VelocityTracker(5);

			function formatBytes(bytes) {
				var value = Math.max(0, Number(bytes) || 0);
				if (value >= 1073741824) return (value / 1073741824).toFixed(2) + ' GB';
				if (value >= 1048576) return (value / 1048576).toFixed(1) + ' MB';
				if (value >= 1024) return (value / 1024).toFixed(1) + ' KB';
				return Math.round(value) + ' B';
			}

			// Format elapsed time (milliseconds to mm:ss)
			function formatElapsed(ms) {
				var totalSeconds = Math.floor(ms / 1000);
				var minutes = Math.floor(totalSeconds / 60);
				var seconds = totalSeconds % 60;
				return minutes > 0 ? minutes + "m " + seconds + "s" : seconds + "s";
			}

			// Helper function to properly join URL paths (avoids double slashes)
			function joinPath(base, path) {
				if (!base) return path;
				if (!path) return base;
				base = base.replace(/\/$/, '');
				path = path.replace(/^\//, '');
				return base + '/' + path;
			}
			
			$(document).ready(function() {
				$('#cancelUploadJobBtn').on('click', requestUploadJobCancel);
				$('#retryUploadJobBtn').on('click', requestUploadJobRetry);

				// Only poll for non-terminal states to avoid unnecessary AJAX + DB load
				var initialStatus = $('#jobStatusValue').text().trim();
				var terminalStates = ['COMPLETED', 'COMPLETED_WITH_ERRORS', 'FAILED', 'CANCELLED'];
				if (terminalStates.indexOf(initialStatus) >= 0) {
					// Single fetch to render final state, then stop
					updateUploadProgress();
				} else {
					updateUploadProgress();
					startPolling();
				}
			});

			function startPolling() {
				if (pollInterval) clearInterval(pollInterval);
				pollInterval = setInterval(updateUploadProgress, pollIntervalMs);
			}

			function updateJobControls(data) {
				var canCancel = data.canCancel && !actionInFlight;
				var canRetry = data.canRetry && !actionInFlight;
				$('#jobStatusValue').text(data.cancelRequested && data.status === 'PROCESSING' ? 'CANCELLING' : data.status);
				$('#cancelUploadJobBtn').toggle(canCancel);
				$('#retryUploadJobBtn').toggle(canRetry);
				if (data.cancelRequested && data.status === 'PROCESSING') {
					$('#jobControlMessage').text('Cancellation requested. The worker will stop at the next safe checkpoint.');
				} else if (data.status === 'CANCELLED') {
					$('#jobControlMessage').text('Processing was cancelled.');
				} else if (data.status === 'FAILED' && data.canRetry) {
					$('#jobControlMessage').text('Processing failed. You can retry from the last durable checkpoint.');
				} else if (data.status === 'PENDING') {
					$('#jobControlMessage').text('Waiting for a worker to pick up this upload.');
				} else {
					$('#jobControlMessage').text('');
				}
			}

			function requestUploadJobCancel() {
				if (actionInFlight) {
					return;
				}
				actionInFlight = true;
				updateJobControls({canCancel: false, canRetry: false, cancelRequested: true, status: 'PROCESSING'});
				$.post(joinPath(starexecRoot, '/services/uploads/jobs/') + uploadJobId + '/cancel')
					.always(function() {
						actionInFlight = false;
						updateUploadProgress();
					});
			}

			function requestUploadJobRetry() {
				if (actionInFlight) {
					return;
				}
				actionInFlight = true;
				$('#jobControlMessage').text('Scheduling retry...');
				$.post(joinPath(starexecRoot, '/services/uploads/jobs/') + uploadJobId + '/retry')
					.done(function(response) {
						if (response && response.success) {
							pollIntervalMs = minPollIntervalMs;
							startPolling();
						} else {
							$('#jobControlMessage').text((response && response.message) || 'Retry could not be scheduled.');
						}
					})
					.fail(function() {
						$('#jobControlMessage').text('Retry could not be scheduled.');
					})
					.always(function() {
						actionInFlight = false;
						updateUploadProgress();
					});
			}
			
			function updateUploadProgress() {
				$.getJSON(
					joinPath(starexecRoot, '/services/uploads/jobs/') + uploadJobId,
					function(data) {
						var rawProgress = Number(data.progressPercentage);
						var rawProcessed = Number(data.totalFilesProcessed);
						var rawFound = Number(data.totalFilesFound);
						var rawBytesRead = Number(data.archiveBytesRead);
						var rawArchiveSize = Number(data.archiveSize);
						var rawSpacesCreated = Number(data.totalSpacesCreated);
						var found = isNaN(rawFound) ? 0 : Math.max(0, rawFound);
						var processed = isNaN(rawProcessed) ? 0 : Math.max(0, rawProcessed);
						var bytesRead = isNaN(rawBytesRead) ? 0 : Math.max(0, rawBytesRead);
						var archiveSize = isNaN(rawArchiveSize) ? 0 : Math.max(0, rawArchiveSize);
						var spacesCreated = isNaN(rawSpacesCreated) ? 0 : Math.max(0, rawSpacesCreated);
						if (found > 0) {
							processed = Math.min(processed, found);
						}
						var progress = isNaN(rawProgress) ? 0 : Math.max(0, Math.min(100, rawProgress));
						var status = data.status;
						var phase = data.phase || status;
						updateJobControls(data);
						$('#jobPhaseValue').text(phase);
						
						// Update progress bar
						$('#uploadProgressBarFill').css('width', progress + '%');
						$('#uploadPercentageText').text(progress + '%');
						
						// Update remaining detail rows
						$('#spacesCreatedValue').text(spacesCreated);
						
						// Time Estimation & Velocity
						var elapsedMs = data.elapsedTimeMs || 0;
						$('#elapsedTimeValue').text(formatElapsed(Math.max(0, elapsedMs)));
						
						if (status !== 'COMPLETED' && status !== 'COMPLETED_WITH_ERRORS' && status !== 'FAILED' && status !== 'CANCELLED') {
							if (lastPhase !== null && lastPhase !== phase) {
								velocityTracker.reset();
							}
							lastPhase = phase;
							if (phase === 'EXTRACTING') {
								velocityTracker.addDataPoint(bytesRead);
								var byteVelocity = velocityTracker.getVelocity();
								if (byteVelocity !== null) {
									if (byteVelocity === 0 && !data.isStuck) {
										$('#velocityValue').text('(Extracting...)');
									} else {
										$('#velocityValue').text(formatBytes(byteVelocity) + '/s');
									}
								}
							} else {
								velocityTracker.addDataPoint(processed);
								var velocity = velocityTracker.getVelocity();
								if (velocity !== null) {
									if (velocity === 0 && !data.isStuck && found > 0) {
										$('#velocityValue').text('(Processing...)');
									} else {
										$('#velocityValue').text(velocity.toFixed(2) + ' files/s');
									}
								}
							}
						}
						
						// Update Pulse (Heartbeat)
							var isTerminal = (status === 'COMPLETED' || status === 'COMPLETED_WITH_ERRORS' || status === 'FAILED' || status === 'CANCELLED');
							if (isTerminal) {
								// Terminal state: show finished indicator, not a stale timestamp
								$('#pulseIndicator').css({'background': '#9e9e9e', 'border-radius': '50%'});
								$('#pulseIndicator').removeClass('pulse-stuck pulse-active');
								$('#lastActiveTime').text('Finished');
								$('#lastActiveValue').css('color', '#999');
							} else if (data.lastHeartbeat) {
							var lastActive = new Date(data.lastHeartbeat);
							var secondsAgo = Math.floor((new Date() - lastActive) / 1000);
							var timeStr = secondsAgo < 5 ? 'Just now' : secondsAgo + 's ago';
							if (secondsAgo > 60) {
								var mins = Math.floor(secondsAgo / 60);
								timeStr = mins + 'm ' + (secondsAgo % 60) + 's ago';
							}
							$('#lastActiveTime').text(timeStr);
							
							// Color code the pulse
							if (data.isStuck) {
								$('#pulseIndicator').css({'background': 'red', 'border-radius': '0'}); // Square
								$('#pulseIndicator').addClass('pulse-stuck');
								$('#lastActiveValue').css('color', 'red');
								$('#lastActiveTime').text(timeStr + ' (STALLED)');
							} else if (secondsAgo < 60) {
								$('#pulseIndicator').css({'background': '#4CAF50', 'border-radius': '50%'}); // Circle
								$('#pulseIndicator').removeClass('pulse-stuck');
								$('#pulseIndicator').addClass('pulse-active');
								$('#lastActiveValue').css('color', 'inherit');
							} else {
								$('#pulseIndicator').css({'background': '#FFC107', 'border-radius': '50%'}); // Circle
								$('#pulseIndicator').removeClass('pulse-stuck pulse-active');
								$('#lastActiveValue').css('color', 'inherit');
							}
						}

						if (status === 'COMPLETED') {
							clearInterval(pollInterval);
							$('#uploadPhaseText').text('Upload complete!');
							$('#uploadPhaseText').css('color', 'green');
							$('#uploadPercentageText').text('100%');
							$('#uploadProgressBarFill').css('background', '#4CAF50');
							$('#uploadProgressBarFill').css('width', '100%');
							$('#velocityValue').text('Done');
						} else if (status === 'COMPLETED_WITH_ERRORS') {
							clearInterval(pollInterval);
							$('#uploadPhaseText').text('Upload finished with some errors.');
							$('#uploadPhaseText').css('color', '#ff9800');
							$('#uploadPercentageText').text('100%');
							$('#uploadProgressBarFill').css('background', '#ff9800');
							$('#uploadProgressBarFill').css('width', '100%');
							$('#velocityValue').text('Done');
							$('#errorMessageRow').show();
							$('#errorMessageValue').text(data.errorMessage || 'Some files were skipped. Check below for details.');
						} else if (status === 'FAILED') {
							clearInterval(pollInterval);
							$('#uploadPhaseText').text('Upload failed.');
							$('#uploadPhaseText').css('color', 'red');
							$('#velocityValue').text('Failed');
							$('#errorMessageRow').show();
							$('#errorMessageValue').text(data.errorMessage || 'Unknown error');
							$('#uploadProgressBarFill').css('background', '#f44336');
						} else if (status === 'CANCELLED') {
							clearInterval(pollInterval);
							$('#uploadPhaseText').text('Upload processing cancelled.');
							$('#uploadPhaseText').css('color', '#666');
							$('#velocityValue').text('Cancelled');
							$('#uploadProgressBarFill').css('background', '#9e9e9e');
						} else if (status === 'PENDING') {
							$('#uploadPhaseText').text('Upload is queued for processing...');
						} else if (data.cancelRequested) {
							$('#uploadPhaseText').text('Cancelling after current safe checkpoint...');
						} else {
							// Adaptive polling logic across (phase, archiveBytesRead, totalFilesFound, totalFilesProcessed, totalSpacesCreated)
							var pollKey = [phase, bytesRead, found, processed, spacesCreated].join('|');
							if (lastPollKey === pollKey) {
								// No progress: increase interval (exponential backoff)
								if (pollIntervalMs < maxPollIntervalMs) {
									pollIntervalMs = Math.min(pollIntervalMs * 1.5, maxPollIntervalMs);
									startPolling();
								}
							} else if (lastPollKey !== null) {
								// Progress made: reset to baseline for responsiveness
								if (pollIntervalMs !== minPollIntervalMs) {
									pollIntervalMs = minPollIntervalMs;
									startPolling();
								}
							}
							lastPollKey = pollKey;
							lastProcessed = processed;
							
							if (phase === 'EXTRACTING') {
								var extractText = 'Extracting archive...';
								if (bytesRead > 0 || archiveSize > 0) {
									extractText += ' ' + formatBytes(bytesRead);
									if (archiveSize > 0) {
										extractText += ' / ' + formatBytes(archiveSize);
									}
								}
								if (found > 0) {
									extractText += ' (' + found + ' files extracted)';
								}
								$('#uploadPhaseText').text(extractText);
							} else if (found === 0) {
								$('#uploadPhaseText').text('Scanning archive...');
							} else {
								$('#uploadPhaseText').text(processed + ' of ' + found + ' benchmarks');
							}
						}
					}
				).fail(function() {
					$('#uploadPhaseText').text('Connection lost, retrying...');
					$('#uploadPhaseText').css('color', 'orange');
					// If request fails, slow down polling
					pollIntervalMs = Math.min(pollIntervalMs + 5000, maxPollIntervalMs);
					startPolling();
				});
			}
		</script>
	</c:if>
	
	<h3 class="upload-section-title">Upload Progress<c:if test="${not isNewSystem}"> (Legacy)</c:if></h3>
	<div class="upload-table-wrapper">
		<table class="shaded">
			<thead>
			<tr>
				<th>Attribute</th>
				<th>Value</th>
			</tr>
			</thead>
			<tbody>
			<c:choose>
				<c:when test="${isNewSystem}">
					<tr>
						<td>progress</td>
						<td>
							<div id="uploadPhaseText">Loading...</div>
							<div id="uploadProgressBar">
								<div id="uploadProgressBarFill"></div>
								<div id="uploadPercentageText">0%</div>
							</div>
						</td>
					</tr>
					<tr>
						<td>last active (pulse)</td>
						<td id="lastActiveValue">
							<span id="pulseIndicator"></span>
							<strong id="lastActiveTime">Checking...</strong>
						</td>
					</tr>
					<tr>
						<td>elapsed time / velocity</td>
						<td>
							<span id="elapsedTimeValue">0s</span>
							<span class="upload-separator">|</span>
							<span id="velocityValue" class="upload-velocity">(Calculating...)</span>
						</td>
					</tr>
					<tr>
						<td>job status</td>
						<td id="jobStatusValue">${newJob.status}</td>
					</tr>
					<tr id="jobPhaseRow">
						<td>phase</td>
						<td id="jobPhaseValue">${newJob.effectivePhase}</td>
					</tr>
					<tr>
						<td>directories scanned</td>
						<td id="spacesCreatedValue">${newJob.totalSpacesCreated}</td>
					</tr>
					<tr>
						<td>created at</td>
						<td><fmt:formatDate pattern="MMM dd yyyy HH:mm" value="${newJob.createdAt}"/></td>
					</tr>
					<tr id="jobControlsRow">
						<td>controls</td>
						<td>
							<button type="button" id="cancelUploadJobBtn" style="${(newJob.status eq 'PENDING' or newJob.status eq 'PROCESSING') and not newJob.cancelRequested ? '' : 'display: none;'}">cancel processing</button>
							<button type="button" id="retryUploadJobBtn" style="${(newJob.status eq 'FAILED' or newJob.status eq 'CANCELLED') and newJob.retryCount lt newJob.maxRetries ? '' : 'display: none;'}">retry</button>
							<span id="jobControlMessage" class="upload-control-message"></span>
						</td>
					</tr>
					<tr id="errorMessageRow" style="${(not empty newJob.errorMessage or newJob.status eq 'COMPLETED_WITH_ERRORS') ? '' : 'display: none;'}">
						<td>error log</td>
						<td id="errorMessageValue"><c:out value="${newJob.errorMessage}"/></td>
					</tr>
				</c:when>
				<c:otherwise>
					<tr>
						<td>upload date</td>
						<td><fmt:formatDate pattern="MMM dd yyyy"
						                    value="${status.uploadDate}"/></td>
					</tr>
					<tr>
						<td>file upload complete</td>
						<td>${status.fileUploadComplete}</td>
					</tr>
					<tr>
						<td>file extraction complete</td>
						<td>${status.fileExtractionComplete}</td>
					</tr>
					<tr>
						<td>begun validating</td>
						<td>${status.processingBegun}</td>
					</tr>
					<tr>
						<td>total benchmarks</td>
						<td>${status.totalBenchmarks}</td>
					</tr>
					<tr>
						<td>validated benchmarks</td>
						<td>${status.validatedBenchmarks}</td>
					</tr>
					<tr>
						<td>benchmarks failing validation</td>
						<td>${status.failedBenchmarks}</td>
					</tr>
					<tr>
						<td>completed benchmarks</td>
						<td>${status.completedBenchmarks}</td>
					</tr>
					<tr>
						<td>total spaces</td>
						<td>${status.totalSpaces}</td>
					</tr>
					<tr>
						<td>completed spaces</td>
						<td>${status.completedSpaces}</td>
					</tr>
					<tr>
						<td>entire upload complete</td>
						<td>${status.everythingComplete}</td>
					</tr>
					<tr>
						<td>upload error message</td>
						<td><c:out value="${status.errorMessage}"/></td>
					</tr>
				</c:otherwise>
			</c:choose>
			</tbody>
		</table>
	</div>
	
	<c:if test="${not isNewSystem}">
		<c:if test="${not empty badBenches}">
			<h3 class="upload-section-title upload-section-title--error">Failed Benchmarks</h3>
			<div class="upload-table-wrapper">
				<table class="shaded">
					<thead>
					<tr>
						<th>Name</th>
						<th>Output</th>
					</tr>
					</thead>
					<tbody>
					<c:forEach var="bench" items="${badBenches}">
						<tr>
							<td><c:out value="${bench.name}"/></td>
							<td>
								<a href="${starexecRoot}/services/uploads/stdout/${bench.id}">view</a>
							</td>
						</tr>
					</c:forEach>
					</tbody>
				</table>
			</div>
		</c:if>
	</c:if>

	<div class="upload-footer">
		<a id="returnLink" href="${starexecRoot}/secure/explore/spaces.jsp<c:if test="${returnSpaceId != null && returnSpaceId > 0}">?id=${returnSpaceId}</c:if>">back</a>
		<span class="upload-footer-hint">(Upload continues in the background &mdash; safe to navigate away)</span>
	</div>

</star:template>
