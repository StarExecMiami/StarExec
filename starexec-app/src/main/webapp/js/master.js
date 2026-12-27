/**
 * StarExec namespace
 * Let's try to put global vars here going forward
 */
var star = star || {};

/** Pause polling on navigation and resume it on history restoration. */
star.startPagePolling = function (refresh, delay) {
  var timer = null;

  function start() {
    if (timer === null) {
      timer = window.setInterval(refresh, delay);
    }
  }

  window.addEventListener("pagehide", function () {
    if (timer !== null) {
      window.clearInterval(timer);
      timer = null;
    }
  });
  window.addEventListener("pageshow", function (event) {
    if (event.persisted) {
      start();
    }
  });
  start();
};

/**
 * CSRF Protection Setup
 *
 * Reads the CSRF token from the <meta name="csrf-token"> tag injected by
 * head.tag and:
 *   1. Attaches it as the X-CSRF-Token header on every jQuery AJAX request
 *      (covers all $.post / $.ajax / DataTables server-side requests).
 *   2. For URL-encoded forms: injects a hidden csrfToken field (readable via
 *      request.getParameter() in Tomcat filters).
 *   3. For multipart/form-data forms: appends csrfToken to the action URL as
 *      a query parameter. Tomcat's CsrfFilter cannot read body parameters from
 *      multipart requests via request.getParameter() at the filter level
 *      (before the servlet's @MultipartConfig is applied to the request).
 *      Query-string parameters are always available via request.getParameter()
 *      regardless of body content-type.
 */
(function () {
  "use strict";

  var csrfToken = $('meta[name="csrf-token"]').attr("content");
  var csrfHeader = $('meta[name="csrf-header"]').attr("content") || "X-CSRF-Token";

  if (!csrfToken) {
    return; // not on a page with a session (e.g. public pages)
  }

  // 1. Global jQuery AJAX setup — attaches header to every AJAX request
  $.ajaxSetup({
    beforeSend: function (xhr, settings) {
      // Only attach to same-origin requests
      if (settings.crossDomain) return;
      xhr.setRequestHeader(csrfHeader, csrfToken);
    },
  });

  function injectCsrfToken(form) {
    var $form = $(form);
    var action = $form.attr("action") || "";
    var resolvedUrl;
    try {
      resolvedUrl = new URL(action || window.location.href, window.location.href);
    } catch (e) {
      return; // fail closed: never attach CSRF token to an unparseable action URL
    }
    if (resolvedUrl.origin !== window.location.origin) {
      return; // never leak the session CSRF token to cross-origin form targets
    }

    var enctype = ($form.attr("enctype") || "").toLowerCase();
    var isMultipart = enctype.indexOf("multipart") >= 0;

    if (isMultipart) {
      if (!resolvedUrl.searchParams.has("csrfToken")) {
        resolvedUrl.searchParams.append("csrfToken", csrfToken);
        var isAbsolute = action.indexOf("://") > 0 || action.indexOf("//") === 0;
        var newAction = isAbsolute
          ? resolvedUrl.href
          : resolvedUrl.pathname + resolvedUrl.search + resolvedUrl.hash;
        $form.attr("action", newAction);
      }
    } else {
      if ($form.find('input[name="csrfToken"]').length === 0) {
        $form.append($("<input>", { type: "hidden", name: "csrfToken", value: csrfToken }));
      }
    }
  }

  document.addEventListener("submit", function (e) {
    if (e.target && e.target.tagName === "FORM") {
      injectCsrfToken(e.target);
    }
  }, true);
})();

/**
 * Contains javascript relevant to all pages within starexec
 */

// When the document is ready to be executed on
$(document).ready(function () {
  "use strict";

  // If the JSP contains a single message to display to the user...
  if ($(".message").length == 1) {
    // Extract the text from the message element
    var messageText = $(".message").text();

    // Determine which class it is (error, warn, info, success)
    // This class MUST come first in the class list if specified in HTML
    var messageClass = $(".message").attr("class").split(" ")[0];

    // Remove the old message element from the DOM
    $(".message").remove();

    // Show the message to the user (we do this programatically so we can re-use code)
    showMessage(messageClass, messageText, 10000);
  }

  // Setup navigation submenus with accessibility support
  var $navItems = $("#pageHeader nav > ul > li");

  // Mouse hover handling
  $navItems.on("mouseenter", function () {
    var $submenu = $(this).find("ul.subnav");
    var $trigger = $(this).find("> a[aria-haspopup]");

    $submenu.stop(true, true);
    $submenu.slideDown("fast").show();
    $trigger.attr("aria-expanded", "true");
  }).on("mouseleave", function () {
    var $submenu = $(this).find("ul.subnav");
    var $trigger = $(this).find("> a[aria-haspopup]");

    $submenu.slideUp("fast");
    $trigger.attr("aria-expanded", "false");
  });

  // Keyboard navigation support
  $navItems.find("> a[aria-haspopup]").on("keydown", function (e) {
    var $parent = $(this).parent();
    var $submenu = $parent.find("ul.subnav");

    switch (e.key) {
      case "Enter":
      case " ":
      case "ArrowDown":
        e.preventDefault();
        $submenu.slideDown("fast").show();
        $(this).attr("aria-expanded", "true");
        $submenu.find("a").first().focus();
        break;
      case "Escape":
        $submenu.slideUp("fast");
        $(this).attr("aria-expanded", "false");
        break;
    }
  });

  // Submenu keyboard navigation
  $navItems.find("ul.subnav a").on("keydown", function (e) {
    var $items = $(this).closest(".subnav").find("a");
    var index = $items.index(this);
    var $parentTrigger = $(this)
      .closest("li")
      .parent()
      .siblings("a[aria-haspopup]");

    switch (e.key) {
      case "ArrowDown":
        e.preventDefault();
        $items.eq((index + 1) % $items.length).focus();
        break;
      case "ArrowUp":
        e.preventDefault();
        $items.eq((index - 1 + $items.length) % $items.length).focus();
        break;
      case "Escape":
        e.preventDefault();
        $(this).closest(".subnav").slideUp("fast");
        $parentTrigger.attr("aria-expanded", "false").focus();
        break;
      case "Tab":
        if (!e.shiftKey && index === $items.length - 1) {
          $(this).closest(".subnav").slideUp("fast");
          $parentTrigger.attr("aria-expanded", "false");
        }
        break;
    }
  });

  // Logout link handlers (moved from inline onclick)
  // Header logout
  $("#logoutLink").on("click", function (e) {
    e.preventDefault();
    logout();
  });

  // Footer logout
  $("#footerLogoutLink").on("click", function (e) {
    e.preventDefault();
    logout();
  });

  // Keyboard activation for action anchors without href (role="button")
  $(document).on("keydown", 'a[role="button"]:not([href])', function (e) {
    if (e.key === "Enter" || e.key === " ") {
      e.preventDefault();
      if (e.originalEvent && e.originalEvent.repeat) {
        return;
      }
      // jQuery UI .button() triggers click on Space keyup; avoid double firing.
      if (e.key === "Enter" || !$(this).hasClass("ui-button")) {
        $(this).trigger("click");
      }
    }
  });

  // Extend jquery functions here
  $.fn.extend({
    toHTMLString: function () {
      return this.prop("outerHTML");
    },
    expandable: function (closed) {
      // Makes a fieldset expandable
      $(this).each(function () {
        var isOpen = !closed;
        var $this = $(this);
        var $legend = $this.children("legend:first");

        $legend.siblings().wrapAll('<div class="expdContainer"></div>');
        $legend.css("cursor", "pointer");
        $legend.data("open", isOpen);

        if (closed) {
          $legend.append("<span> (+)</span>");
          $legend.siblings().hide();
        } else {
          $legend.append("<span> (-)</span>");
        }

        $legend.click(function () {
          isOpen = !isOpen;
          $this.trigger(isOpen ? "open.expandable" : "close.expandable");
          $legend.children("span:last-child").text(isOpen ? " (-)" : " (+)");
          $legend.siblings().slideToggle("fast");
          $legend.data("open", isOpen);
        });
      });
      return $(this);
    },
  });

  if (!isLocalJobPage) {
    checkForHelpFile();
  }

  // A dialog sized to its content (height "auto", jQuery UI's default) grows
  // up to 90% of the window, as getResponsiveDialogConfig in details/job.js
  // does; past that its content scrolls and the buttons stay in view. A
  // dialog with a fixed height, or with its own maxHeight, is left as it is.
  $.widget("ui.dialog", $.ui.dialog, {
    _create: function () {
      if (this.options.height === "auto" && this.options.maxHeight === null) {
        this.options.maxHeight = Math.max(260, Math.floor($(window).height() * 0.9));
      }
      this._super();
    },
  });

  var defaultDialogConfig = {
    modal: true,
    width: 380,
    appendTo: "body",
    autoOpen: true,
  };
  var removeThis = function () {
    $(this).remove();
  };
  star.openDialog = function (config, text, icon) {
    icon = icon || "alert";
    var d = $("<div>");
    d.append("<span class='ui-icon ui-icon-" + icon + "'>");
    d.append(text);
    d.dialog($.extend({}, defaultDialogConfig, config));
    d.on("dialogclose", removeThis);
  };
});

jQuery(function ($) {
  "use strict";

  /**
   * A .table-wrapper whose table is wider than the box scrolls, and keyboard
   * users must be able to reach it to scroll it (WCAG 2.1.1). While it
   * overflows, it is a focusable region named after its fieldset's legend,
   * its table's caption or the heading before it; once its content fits, it
   * leaves the tab order.
   * Boxes whose tabindex or role a page set itself are left alone. Not in the
   * DataTables block below, which returns on pages without DataTables.
   */
  function updateScrollBox(box) {
    var $box = $(box);
    var ours = $box.attr("data-scroll-region") === "true";
    if (!box || (!ours && ($box.is("[tabindex]") || $box.is("[role]")))) {
      return;
    }
    if (box.scrollWidth > box.clientWidth) {
      var name = [
        $box.closest("fieldset").children("legend").first(),
        $box.find("caption").first(),
        $box.prevAll("h1, h2, h3, h4, h5, h6").first(),
      ]
        .map(function ($el) {
          return $el.text().replace(/\s+/g, " ").trim();
        })
        .filter(Boolean)[0];
      $box.attr({
        tabindex: "0",
        role: "region",
        "aria-label": name || "Table",
        "data-scroll-region": "true",
      });
    } else if (ours) {
      $box.removeAttr("tabindex role aria-label data-scroll-region");
    }
  }

  // A box starts or stops overflowing when the window or the table resizes.
  var scrollBoxObserver =
    typeof ResizeObserver === "function"
      ? new ResizeObserver(function (entries) {
          entries.forEach(function (entry) {
            updateScrollBox($(entry.target).closest(".table-wrapper")[0]);
          });
        })
      : null;
  if (!scrollBoxObserver) {
    $(window).on("resize", function () {
      $(".table-wrapper").each(function () {
        updateScrollBox(this);
      });
    });
  }

  star.watchScrollBox = function (box) {
    updateScrollBox(box);
    if (scrollBoxObserver && box) {
      scrollBoxObserver.observe(box);
      $(box)
        .children("table")
        .each(function () {
          scrollBoxObserver.observe(this);
        });
    }
  };

  $(".table-wrapper").each(function () {
    star.watchScrollBox(this);
  });

  // System-wide status notice banner: remember dismissal per message+URL for 7 days.
  var $statusBanner = $("#system-status-message");
  if ($statusBanner.length) {
    var statusStorageKey =
      window.Alerts && window.Alerts.hideDismissedStatusBanner
        ? window.Alerts.hideDismissedStatusBanner("system-status-message")
        : null;

    if (document.getElementById("system-status-message")) {
      $statusBanner.find(".alert__close").on("click", function (event) {
        event.preventDefault();
        if (window.Alerts && statusStorageKey) {
          if (window.Alerts.markDismissedPersistent) {
            window.Alerts.markDismissedPersistent(statusStorageKey);
          } else {
            window.Alerts.markDismissed(statusStorageKey);
          }
          var reduceMotion =
            window.matchMedia &&
            window.matchMedia("(prefers-reduced-motion: reduce)").matches;
          window.Alerts.dismiss("system-status-message", !reduceMotion);
        } else {
          $statusBanner.remove();
        }
      });
    }
  }

  // Per-user trash bin reminder banner above footer: remember dismissal for 7 days.
  var $trashBanner = $("#trash-size-reminder");
  if ($trashBanner.length) {
    if (window.Alerts && window.Alerts.hideDismissedTrashBanner) {
      window.Alerts.hideDismissedTrashBanner("trash-size-reminder");
    }

    if (document.getElementById("trash-size-reminder")) {
      $trashBanner.find(".alert__close").on("click", function (event) {
        event.preventDefault();
        if (window.Alerts && window.Alerts.markTrashBannerDismissed) {
          window.Alerts.markTrashBannerDismissed("trash-size-reminder");
          var reduceMotion =
            window.matchMedia &&
            window.matchMedia("(prefers-reduced-motion: reduce)").matches;
          window.Alerts.dismiss("trash-size-reminder", !reduceMotion);
        } else {
          $trashBanner.remove();
        }
      });
    }
  }
});

/**
 * Special configuration for DataTables
 * https://datatables.net/reference/event/
 */
jQuery(function ($) {
  "use strict";
  /* Everything in here depends on DataTables
   * If DataTables are not used on this page, we can just return
   *
   * It would be ideal if we could put this in a separate file that was
   * only called when DataTables are used, but that would involve some
   * refactoring.
   */
  var extpager;
  var ext;
  try {
    extpager = $.fn.dataTable.ext.pager;
    ext = $.fn.dataTable.ext;
  } catch (e) {
    return;
  }

  /**
   * Custom pager for DataTables
   * Only displays page numbers when there is more than one page
   *   otherwise, hide pagination
   */
  $.extend(extpager, {
    only_when_necessary: function (page, pages) {
      if (pages <= 1) {
        return [];
      } else {
        return extpager["full_numbers"](page, pages);
      }
    },
  });

  ext.errMode = function (settings, techNote, message) {
    showMessage("error", "Internal error populating table", 5000);
    log(
      message +
        "\nhttps://datatables.net/tn/" +
        techNote +
        "\nSettings: " +
        settings,
    );
  };

  /**
   * Event listener called each time a table is drawn/redrawn
   * We want to hide certain UI elements if they are unnecessary
   *
   * It would be better if we could bind this specifically to each DataTable,
   * but they haven't been created yet, so I guess we need an overly broad
   * event listener.
   *
   * DataTables Api is documented at https://datatables.net/reference/api/
   */
  $(document).on("draw.dt", function (e, settings) {
    var that = $(e.target);
    var table = new $.fn.dataTable.Api(settings);
    var info = table.page.info();

    /* This is a somewhat conservative approach to traversing the DOM
     * We might be able to get away with `.next()` instead, but this is
     *   more robust of the order of elements ever changes in the future
     */
    var container = that.parents(".expdContainer");
    var controls = $(table.table().container());
    var footer = controls.find(".dataTables_length, .dataTables_filter, .dt-length, .dt-search");
    var searchTerm = controls.find(".dataTables_filter input, .dt-search input").val();
    controls.find(".dt-paging").toggle(info.pages > 1);
    var selectAll = container.find(".selectWrap");

    // Hide "Show 10 items" and search box if there are fewer than 10 items
    if (info.recordsTotal <= defaultPageSize && !searchTerm) {
      footer.hide();
    } else {
      footer.show();
    }

    // Hide "Select all/none" if there are not multiple records
    if (info.recordsTotal <= 1) {
      selectAll.hide();
    } else {
      selectAll.show();
    }

    /* Update the `list-count` of the container, if one exists */
    $(settings.oInstance) // The DataTable being drawn
      .parents("fieldset")
      .find(".list-count") // Find the label
      .text(info.recordsTotal); // Set the current count
  });

  /**
   * Wide tables scroll inside their own box (.table-wrapper) instead of
   * stretching their container. Skip tables that DataTables already scrolls
   * (scrollX/scrollY) and tables a page has wrapped itself.
   */
  $(document).on("preInit.dt", function (e, settings) {
    var table = $(settings.nTable);
    if (
      settings.oScroll.sX ||
      settings.oScroll.sY ||
      table.closest(".table-wrapper").length
    ) {
      return;
    }
    table.wrap('<div class="table-wrapper table-wrapper--flush"></div>');
    star.watchScrollBox(table.parent()[0]);
  });

  /**
   * DataTables configuration
   * @constructor
   * @dict
   * @param {object} overrides to default configuration
   */
  star.DataTableConfig = function (overrides) {
    var config = {
      sDom: 'rt<"bottom"flpi><"clear">',
      iDisplayStart: 0,
      iDisplayLength: defaultPageSize,
      pagingType: "only_when_necessary",
      sServerMethod: "POST",
      language: { sProcessing: "processing request" },
    };
    $.extend(true, this, config, overrides);
  };

  star.DataTable2Config = function (overrides) {
    var config = {
      layout: {
        topStart: null,
        topEnd: null,
        bottomStart: "pageLength",
        bottomEnd: "search",
        bottom2Start: "info",
        bottom2End: { paging: { type: "full_numbers" } },
      },
      pageLength: defaultPageSize,
      columnDefs: [{ targets: "_all", orderSequence: ["asc", "desc"] }],
      language: { processing: "processing request" },
    };
    $.extend(true, this, config, overrides);
  };
});

function checkForHelpFile() {
  reference = window.location.pathname;

  if (
    reference.length < 5 ||
    $("#uniqueLoginTag").length > 0 ||
    reference.indexOf("j_security_check") >= 0
  ) {
    return;
  }

  argIndex = reference.indexOf("?");
  if (argIndex >= 0) {
    reference = reference.substring(0, argIndex);
  }

  reference = reference.substring(0, reference.length - 4) + ".help";

  $.ajax({
    url: reference,
    type: "HEAD",
    error: function () {},
    success: function () {
      $("#helpTag").addClass("pageFound");
    },
  });
}

/**
 * Enable logging if debugMode is enabled
 * Otherwise, create a dummy function to silently drop log messages
 */
var log = debugMode ? console.log.bind(console) : function () {};

/**
 * Function to display a message to the user using the centralized Alerts utility.
 * This function maintains backwards compatibility with the original API while
 * delegating to the modern Alerts system for better semantics and styling.
 *
 * CENTRALIZED ALERTING: This function now uses window.Alerts internally.
 * All 232+ existing callers continue to work without any changes.
 *
 * @param type The type of the message:
 *             - "error" or "err" → red alert
 *             - "warn" or "warning" → orange alert
 *             - "info" → blue alert
 *             - "success" → green alert
 * @param message The message to display (can contain HTML)
 * @param duration How long (in milliseconds) before auto-closing.
 *                 Anything <= 0 disables auto-hide.
 */
function showMessage(type, message, duration) {
  // Normalize type names for backwards compatibility
  var normalizedType = type;
  if (type === "warn") {
    normalizedType = "warning";
  } else if (type === "err") {
    normalizedType = "error";
  }

  // Validate that Alerts utility is available
  if (typeof window.Alerts === "undefined") {
    log("Alerts utility not loaded, falling back to legacy message system");
    showMessageLegacy(type, message, duration);
    return;
  }

  // Generate unique ID for this alert
  var alertId =
    "alert-" + Date.now() + "-" + Math.random().toString(36).substr(2, 9);

  // Create alert using centralized utility
  var alertElement = Alerts.create({
    id: alertId,
    type: normalizedType,
    message: message,
    dismissible: true,
    role: "alert",
  });

  // Insert into page (prepend to body, matching original behavior)
  Alerts.insert(alertElement, "body", "prepend");

  // Setup auto-dismiss timer (matching original behavior)
  if (duration > 0) {
    var timerId = setTimeout(function () {
      // Use Alerts utility for consistent dismissal with animation
      Alerts.dismiss(alertId, true);
    }, duration);

    // Store timer ID for potential cancellation
    $(alertElement).data("timer", timerId);
  }
}

/**
 * INTERNAL: Legacy message implementation (fallback only).
 * DO NOT CALL DIRECTLY - use showMessage() instead.
 * This is kept as fallback in case Alerts utility fails to load.
 *
 * @private
 */
function showMessageLegacy(type, message, duration) {
  // Create the element that will allow the user to close the message
  var closeMessage = $("<span class='exit'>X</span>");
  var messageSpan = $("<div></div>").text(message);

  // Create a new DOM element to insert to display the message, and inject its classes and message
  var tmp = "<div><span class='message__icon' aria-hidden='true'></span></div>";
  log(starexecRoot);
  var msg = $(tmp).attr("class", type + " message");
  $(msg).append(messageSpan);
  $(msg).append(closeMessage);

  // When the close element is clicked, close the message and remove it from the DOM
  $(closeMessage).click(function () {
    // If the X is clicked before the message's duration runs out,
    // stop the duration timer and close the element immediately
    clearTimeout($(msg).stop().data("timer"));
    $(msg).slideUp(500, function () {
      $(msg).remove();
    });
  });

  // Hide the message, then put it at the top of the page and slide it down
  $(msg)
    .hide()
    .prependTo($("body"))
    .slideDown(500, function () {
      if (duration > 0) {
        // After the specified duration, slide it up and remove it from the DOM
        $.data(
          this,
          "timer",
          setTimeout(function () {
            $(msg).slideUp(500, function () {
              $(msg).remove();
            });
          }, duration),
        );
      }
    });
}

/**
 * Invalidates the user's session on the server and refreshes
 * the current page to send the user back to the login page.
 */
function logout() {
  $.post(
    starexecRoot + "services/session/logout",
    function (returnData) {
      window.location.href = starexecRoot + "secure/index.jsp";
    },
    "json",
  ).fail(function () {
    showMessage(
      "error",
      "There was an error logging you out. Please try refreshing this page or restarting your browser",
      5000,
    );
  });
}

/**
 * Extracts parameters from the URL by name
 *
 * @param name the name of the variable to extract from the URL
 */
function getParameterByName(name) {
  var match = RegExp("[?&]" + name + "=([^&]*)").exec(window.location.search);
  return match && decodeURIComponent(match[1].replace(/\+/g, " "));
}

/**
 * Converts text to html encoded text
 * @param s - text to encode
 * @author Vivek Sardeshmukh
 */
function HtmlEncode(s) {
  var el = document.createElement("div");
  el.innerText = el.textContent = s;
  s = el.innerHTML;
  return s;
}

function addValidators() {
  $.validator.addMethod("regex", function (value, element, str) {
    var re = new RegExp(str);
    return this.optional(element) || re.test(value);
  });
  $.validator.addMethod("regexIgnoreCase", function (value, element, str) {
    var re = new RegExp(str, "i");
    return this.optional(element) || re.test(value);
  });
  $.validator.addMethod("jspregex", function (value, element, str) {
    return !element.validity.patternMismatch;
  });
  $.validator.addMethod("interval", function (value, element, str) {
    return value == 0 || value >= 10;
  });
}

/**
 * Returns the regular expression used to validate primitive names
 */
function getPrimNameRegex() {
  return "^[\\w\\-\\.\\+\\^\\s]+$";
}

/**
 * Returns the regular expression used to validate primitive descriptions
 */
function getPrimDescRegex() {
  return "^[^<>\"\'%;)(&]{0,1024}$";
}

/**
 * Returns the regular expression used to validate user names
 */
function getUserNameRegex() {
  return "^[a-zA-Z\\-'\\s]+$";
}

/**
 * Returns the regexp for validating names of GridEngine queues.
 */
function getQueueNameRegex() {
  return "^[\\w]+$";
}

/**
 * Returns true if the string is "true" and false otherwise
 * @param string
 * @returns {Boolean}
 */
function parseBoolean(string) {
  if (typeof string === "undefined") {
    return false;
  }
  return string.trim().toLowerCase() == "true";
}

/**
 * Returns true if the given string is not undefined, null, or empty
 * @param string
 * @returns {Boolean}
 */
function stringExists(string) {
  return typeof string != "undefined" && string != null && string.length > 0;
}

function getStatusCode(code) {
  sc = code.statusCode;
  if (typeof sc == "undefined") {
    return null;
  }
  return parseInt(sc);
}

function setInputToValue(inputSelector, value) {
  $(inputSelector).val(value);
}

/**
 * Reads a status code encoded as a json object, prints its message if it has one, and returns
 * true or false depending on whether it was a success status.
 * If the "code" object is not actually a status code, returns true
 */
function parseReturnCode(code, printMessage) {
  if (typeof printMessage == "undefined") {
    printMessage = true;
  }

  s = code.success;

  //we didn't get back a status code
  if (typeof s == "undefined" || s == null) {
    return true;
  }

  m = code.message;

  if (code.devMessage) {
    log(code.devMessage);
  }

  if (printMessage && stringExists(m)) {
    if (s) {
      showMessage("success", m, 5000);
    } else {
      showMessage("error", m, 5000);
    }
  }

  return s;
}

function setJqueryButtonText(buttonSelector, txt) {
  $(buttonSelector + " .ui-button-text").html(txt);
}

function handleAjaxError(textStatus) {
  if (textStatus != "abort") {
    showMessage("error", "Internal error populating data table", 5000);
  }
}

// returns the string we use throughout Starexec for the DataTables sDom argument,
// which specifies the layout of the tables (pagination, sorting, filtering, and so on).
function getDataTablesDom() {
  return 'rt<"bottom"flpi><"clear">';
}

/**
 * A helper function that will be passed a return code from an AJAX request.
 * If request was sucessful, reload the page.
 * Otherwise, display an error message and close the current dialog.
 * One gotcha: in order for this function to close the current dialog, it must
 * be bound to the current dialog. In most cases, this means passing the
 * function as such:
 *     $.post(
 *         url,
 *         data,
 *         star.reloadOnSucess.bind(this),
 *         "json"
 *     );
 */
star.reloadOnSucess = function (returnCode, printMessage) {
  if (parseReturnCode(returnCode, printMessage)) {
    window.location.reload(true);
  } else if (this !== window) {
    $(this).dialog("close");
  } else {
    log("reloadOnSucess called without .bind(this)");
  }
};
