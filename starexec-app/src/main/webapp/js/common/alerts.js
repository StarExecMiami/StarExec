/**
 * Alert Utilities Module
 * Provides reusable functionality for alert/notification management
 * including dismiss, persistence, and accessibility features
 */

(function (window) {
  "use strict";

  // Create the alerts namespace
  var Alerts = {
    /**
     * Dismiss an alert element by ID
     * Supports smooth fade-out animation before removal
     * @param {string} alertId - The ID of the alert element to dismiss
     * @param {boolean} animate - Whether to animate the dismissal (default: true)
     * @param {function} callback - Optional callback after dismissal
     */
    dismiss: function (alertId, animate, callback) {
      var alertEl = document.getElementById(alertId);
      if (!alertEl) {
        console.warn("Alert element not found: " + alertId);
        return;
      }

      var duration = animate !== false ? 150 : 0;
      var performDismiss = function () {
        if (alertEl.parentNode) {
          alertEl.parentNode.removeChild(alertEl);
        }
        if (typeof callback === "function") {
          callback();
        }
      };

      if (animate !== false) {
        alertEl.style.transition = "opacity " + duration + "ms ease-out";
        alertEl.style.opacity = "0";
        setTimeout(performDismiss, duration);
      } else {
        performDismiss();
      }
    },

    /**
     * Create a new alert element with standard structure
     * @param {object} config - Configuration object
     * @param {string} config.id - Unique identifier for the alert
     * @param {string} config.type - Alert type: 'success', 'error', 'warning', 'info'
     * @param {string} config.title - Optional title/strong text
     * @param {string} config.message - Alert message (can contain HTML)
     * @param {boolean} config.dismissible - Whether to show dismiss button (default: true)
     * @param {string} config.icon - Optional SVG or icon HTML
     * @param {string} config.role - ARIA role (default: 'alert')
     * @returns {HTMLElement} The created alert element
     */
    create: function (config) {
      config = config || {};
      var id = config.id || "alert-" + Date.now();
      var type = config.type || "info";
      var dismissible = config.dismissible !== false;
      var role = config.role || "alert";

      // Create main alert container
      var alertDiv = document.createElement("div");
      alertDiv.id = id;
      alertDiv.className = "alert alert--" + type;
      alertDiv.setAttribute("role", role);

      // Add icon if provided
      if (config.icon) {
        var iconSpan = document.createElement("span");
        iconSpan.className = "alert__icon";
        iconSpan.innerHTML = config.icon;
        alertDiv.appendChild(iconSpan);
      }

      // Create content container
      var contentDiv = document.createElement("div");
      contentDiv.className = "alert__content";

      // Add title if provided
      if (config.title) {
        var titleSpan = document.createElement("strong");
        titleSpan.className = "alert__title";
        titleSpan.textContent = config.title;
        contentDiv.appendChild(titleSpan);

        if (config.message) {
          contentDiv.appendChild(document.createTextNode(": "));
        }
      }

      // Add message (plain text by default; HTML requires explicit opt-in)
      if (config.message) {
        if (config.allowHtml === true) {
          var msgSpan = document.createElement("span");
          msgSpan.innerHTML = config.message;
          contentDiv.appendChild(msgSpan);
        } else {
          contentDiv.appendChild(document.createTextNode(config.message));
        }
      }

      alertDiv.appendChild(contentDiv);

      // Add dismiss button if needed
      if (dismissible) {
        var closeBtn = document.createElement("button");
        closeBtn.type = "button";
        closeBtn.className = "alert__close";
        closeBtn.setAttribute("aria-label", "Dismiss");
        closeBtn.innerHTML = "&times;";
        closeBtn.onclick = function (e) {
          e.preventDefault();
          Alerts.dismiss(id);
        };
        alertDiv.appendChild(closeBtn);
      }

      return alertDiv;
    },

    /**
     * Insert an alert into the DOM
     * @param {HTMLElement} alertElement - The alert element to insert
     * @param {string|HTMLElement} target - Target element or selector for insertion
     * @param {string} position - Insertion position: 'before', 'after', 'prepend', 'append' (default: 'prepend')
     */
    insert: function (alertElement, target, position) {
      position = position || "prepend";
      var targetEl =
        typeof target === "string" ? document.querySelector(target) : target;

      if (!targetEl) {
        console.warn("Target element not found");
        return;
      }

      if (position === "before") {
        targetEl.parentNode.insertBefore(alertElement, targetEl);
      } else if (position === "after") {
        targetEl.parentNode.insertBefore(alertElement, targetEl.nextSibling);
      } else if (position === "append") {
        targetEl.appendChild(alertElement);
      } else {
        // prepend (default)
        targetEl.insertBefore(alertElement, targetEl.firstChild);
      }
    },

    /**
     * Show or hide an alert
     * @param {string} alertId - The ID of the alert element
     * @param {boolean} show - Whether to show (true) or hide (false)
     */
    setVisible: function (alertId, show) {
      var alertEl = document.getElementById(alertId);
      if (!alertEl) return;
      alertEl.style.display = show ? "" : "none";
    },

    /**
     * Replace alert message/content
     * @param {string} alertId - The ID of the alert element
     * @param {object} updates - Object with properties to update (title, message, type)
     */
    update: function (alertId, updates) {
      var alertEl = document.getElementById(alertId);
      if (!alertEl) return;

      if (updates.type) {
        alertEl.className = alertEl.className.replace(
          /alert--\w+/,
          "alert--" + updates.type,
        );
      }

      if (updates.title || updates.message) {
        var contentDiv =
          alertEl.querySelector(".alert__content") ||
          alertEl.querySelector(".alert-content");
        if (contentDiv) {
          contentDiv.innerHTML = "";
          if (updates.title) {
            var titleSpan = document.createElement("strong");
            titleSpan.textContent = updates.title;
            contentDiv.appendChild(titleSpan);
            if (updates.message) {
              contentDiv.appendChild(document.createTextNode(": "));
            }
          }
          if (updates.message) {
            contentDiv.appendChild(document.createTextNode(updates.message));
          }
        }
      }
    },

    /**
     * Store alert dismissal in session storage
     * Allows alerts to remain dismissed for the session
     * @param {string} alertId - The ID of the alert
     */
    markDismissed: function (alertId) {
      try {
        sessionStorage.setItem("alert_dismissed_" + alertId, "true");
      } catch (e) {
        console.warn("Unable to store dismissal: " + e.message);
      }
    },

    /**
     * Check if an alert was previously dismissed in this session
     * @param {string} alertId - The ID of the alert
     * @returns {boolean} Whether the alert was dismissed
     */
    wasDismissed: function (alertId) {
      try {
        return sessionStorage.getItem("alert_dismissed_" + alertId) === "true";
      } catch (e) {
        return false;
      }
    },

    /**
     * Clear session dismissal for an alert
     * @param {string} alertId - The ID of the alert
     */
    clearDismissed: function (alertId) {
      try {
        sessionStorage.removeItem("alert_dismissed_" + alertId);
      } catch (e) {
        console.warn("Unable to clear dismissal: " + e.message);
      }
    },

    /** Default persistent dismissal TTL for status and trash notices (7 days). */
    DEFAULT_DISMISS_TTL_MS: 7 * 24 * 60 * 60 * 1000,

    /**
     * Store alert dismissal in localStorage with a bounded TTL, falling back to
     * sessionStorage if localStorage is unavailable or blocked (e.g. private mode).
     * @param {string} alertId - The storage key suffix for the alert
     * @param {number} ttlMs - Time-to-live in milliseconds (defaults to 7 days)
     * @param {object} metadata - Optional extra fields stored alongside expiresAt
     */
    markDismissedPersistent: function (alertId, ttlMs, metadata) {
      var ttl =
        typeof ttlMs === "number" && ttlMs > 0
          ? ttlMs
          : Alerts.DEFAULT_DISMISS_TTL_MS;
      var now = Date.now();
      var payload = { dismissedAt: now, expiresAt: now + ttl };
      if (metadata && typeof metadata === "object") {
        for (var k in metadata) {
          if (Object.prototype.hasOwnProperty.call(metadata, k)) {
            payload[k] = metadata[k];
          }
        }
      }
      var stored = false;
      try {
        if (typeof localStorage !== "undefined" && localStorage) {
          localStorage.setItem(
            "alert_dismissed_" + alertId,
            JSON.stringify(payload),
          );
          stored = true;
        }
      } catch (e) {
        console.warn("Unable to store persistent dismissal: " + e.message);
      }
      if (!stored) {
        Alerts.markDismissed(alertId);
      }
    },

    /**
     * Read a persistent dismissal record from localStorage if still unexpired.
     * Cleans up expired or corrupted entries automatically.
     * @param {string} alertId - The storage key suffix
     * @param {number} nowMs - Optional current timestamp override (for testing)
     * @returns {object|null} Parsed record if active, null otherwise
     */
    _readPersistentDismissal: function (alertId, nowMs) {
      var now = typeof nowMs === "number" ? nowMs : Date.now();
      var storageKey = "alert_dismissed_" + alertId;
      try {
        if (typeof localStorage === "undefined" || !localStorage) {
          return null;
        }
        var raw = localStorage.getItem(storageKey);
        if (!raw) {
          return null;
        }
        var parsed = JSON.parse(raw);
        if (
          !parsed ||
          typeof parsed !== "object" ||
          typeof parsed.expiresAt !== "number"
        ) {
          localStorage.removeItem(storageKey);
          return null;
        }
        if (now >= parsed.expiresAt) {
          localStorage.removeItem(storageKey);
          Alerts.clearDismissed(alertId);
          return null;
        }
        return parsed;
      } catch (e) {
        return null;
      }
    },

    /**
     * Check whether an alert was persistently dismissed within its TTL,
     * falling back to sessionStorage when localStorage has no active record.
     * @param {string} alertId - The storage key suffix
     * @param {number} nowMs - Optional current timestamp override
     * @returns {boolean}
     */
    wasDismissedPersistent: function (alertId, nowMs) {
      var record = Alerts._readPersistentDismissal(alertId, nowMs);
      if (record) {
        return true;
      }
      return Alerts.wasDismissed(alertId);
    },

    /**
     * Clear both persistent (localStorage) and session (sessionStorage) dismissals.
     * @param {string} alertId - The storage key suffix
     */
    clearDismissedPersistent: function (alertId) {
      try {
        if (typeof localStorage !== "undefined" && localStorage) {
          localStorage.removeItem("alert_dismissed_" + alertId);
        }
      } catch (e) {
        console.warn("Unable to clear persistent dismissal: " + e.message);
      }
      Alerts.clearDismissed(alertId);
    },

    /**
     * Derive the deterministic storage key suffix for a status notice
     * @param {string} messageText - The trimmed text of the notice
     * @param {string} url - Optional notice URL so URL updates invalidate dismissal
     * @returns {string} Storage key suffix
     */
    getStatusStorageKey: function (messageText, url) {
      var text = (messageText || "").trim();
      var href = (url || "").trim();
      var signature = href ? text + "\n" + href : text;
      var hash = 0;
      for (var i = 0; i < signature.length; i++) {
        hash = ((hash << 5) - hash + signature.charCodeAt(i)) | 0;
      }
      return "status_notice_" + hash;
    },

    /**
     * Synchronously remove the global status notice if already dismissed within TTL.
     * Called inline right after rendering the banner to prevent FOUC and layout shift.
     * @param {string} bannerId - Element ID (default: 'system-status-message')
     * @param {number} nowMs - Optional current timestamp override
     * @returns {string|null} Storage key suffix if still visible, or null if absent/removed
     */
    hideDismissedStatusBanner: function (bannerId, nowMs) {
      var banner = document.getElementById(bannerId || "system-status-message");
      if (!banner) {
        return null;
      }
      var msgEl = banner.querySelector(".alert__message");
      var linkEl = banner.querySelector(".status-message__link");
      var linkHref =
        linkEl && typeof linkEl.getAttribute === "function"
          ? linkEl.getAttribute("href") || ""
          : "";
      var key = Alerts.getStatusStorageKey(
        msgEl ? msgEl.textContent : banner.textContent,
        linkHref,
      );
      if (Alerts.wasDismissedPersistent(key, nowMs) && banner.parentNode) {
        banner.parentNode.removeChild(banner);
        return null;
      }
      return key;
    },

    /**
     * Derive the storage key suffix for a user's trash bin reminder.
     * @param {string|number} userId - Authenticated user ID
     * @returns {string} Storage key suffix
     */
    getTrashReminderStorageKey: function (userId) {
      return "trash_reminder_" + String(userId || "self");
    },

    /**
     * Persist dismissal of the trash bin reminder with its current size/count snapshot
     * so it stays dismissed for 7 days unless trash grows substantially.
     * @param {string} bannerId - Element ID (default: 'trash-size-reminder')
     * @param {number} ttlMs - Optional TTL override
     * @returns {string|null} Storage key suffix if dismissed
     */
    markTrashBannerDismissed: function (bannerId, ttlMs) {
      var banner = document.getElementById(bannerId || "trash-size-reminder");
      if (!banner || typeof banner.getAttribute !== "function") {
        return null;
      }
      var userId = banner.getAttribute("data-user-id");
      var bytes = parseInt(banner.getAttribute("data-trash-bytes") || "0", 10);
      var items = parseInt(banner.getAttribute("data-trash-items") || "0", 10);
      var key = Alerts.getTrashReminderStorageKey(userId);
      Alerts.markDismissedPersistent(key, ttlMs, {
        totalBytes: isNaN(bytes) ? 0 : bytes,
        itemCount: isNaN(items) ? 0 : items,
      });
      return key;
    },

    /**
     * Synchronously hide the per-user trash bin reminder if dismissed within TTL
     * and trash has not grown significantly since dismissal.
     * @param {string} bannerId - Element ID (default: 'trash-size-reminder')
     * @param {number} nowMs - Optional current timestamp override
     * @returns {string|null} Storage key suffix if still visible, or null if removed/absent
     */
    hideDismissedTrashBanner: function (bannerId, nowMs) {
      var banner = document.getElementById(bannerId || "trash-size-reminder");
      if (!banner || typeof banner.getAttribute !== "function") {
        return null;
      }
      var userId = banner.getAttribute("data-user-id");
      var currentBytes = parseInt(
        banner.getAttribute("data-trash-bytes") || "0",
        10,
      );
      var currentItems = parseInt(
        banner.getAttribute("data-trash-items") || "0",
        10,
      );
      var key = Alerts.getTrashReminderStorageKey(userId);
      var record = Alerts._readPersistentDismissal(key, nowMs);
      var dismissed = false;
      if (record) {
        var prevBytes =
          typeof record.totalBytes === "number" ? record.totalBytes : 0;
        var prevItems =
          typeof record.itemCount === "number" ? record.itemCount : 0;
        var grewSignificantly =
          (prevBytes > 0
            ? currentBytes >= prevBytes * 1.5
            : currentBytes >= 1024 * 1024 * 1024) ||
          (prevItems > 0 && currentItems >= prevItems + 250);
        if (grewSignificantly) {
          Alerts.clearDismissedPersistent(key);
        } else {
          dismissed = true;
        }
      } else if (Alerts.wasDismissed(key)) {
        dismissed = true;
      }
      if (dismissed && banner.parentNode) {
        banner.parentNode.removeChild(banner);
        return null;
      }
      return key;
    },

    /**
     * Clear any stored trash reminder dismissal for the given user (e.g. after emptying trash).
     * @param {string|number} userId - Authenticated user ID
     */
    clearTrashBannerDismissed: function (userId) {
      if (userId === undefined || userId === null || userId === "") {
        return;
      }
      Alerts.clearDismissedPersistent(Alerts.getTrashReminderStorageKey(userId));
    },
  };

  // Export to global scope
  window.Alerts = Alerts;
})(window);
