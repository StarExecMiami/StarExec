/**
 * jQuery heatcolor plugin (clean eval-free implementation preserving legacy API).
 * Computes a background color (element nodes) or text color (text nodes) along a
 * cosine color ramp between minval and maxval.
 */
(function ($) {
  "use strict";

  function toHexByte(channel, lightness) {
    var adjusted = Math.floor(channel + lightness * (256 - channel));
    var clamped = Math.max(0, Math.min(255, adjusted));
    var hex = clamped.toString(16);
    return hex.length === 1 ? "0" + hex : hex;
  }

  function computeHeatColor(value, minVal, maxVal, settings) {
    var position = maxVal === minVal ? 0.5 : (value - minVal) / (maxVal - minVal);
    var isRoygbiv = settings.colorStyle === "roygbiv";
    var offset = isRoygbiv
      ? 0.5 * position + 1.7 * (1 - position)
      : position + 0.2 + 5.5 * (1 - position);
    var angle = offset + position * 2 * Math.PI;
    if (!isRoygbiv) {
      angle = -angle;
    }
    var scale = 128;
    var r = toHexByte(Math.floor((Math.cos(angle) + 1) * scale), settings.lightness);
    var g = toHexByte(
      Math.floor((Math.cos(angle + Math.PI / 2) + 1) * scale),
      settings.lightness,
    );
    var b = toHexByte(
      Math.floor((Math.cos(angle + Math.PI) + 1) * scale),
      settings.lightness,
    );
    return "#" + r + g + b;
  }

  $.fn.heatcolor = function (valueFunction, options) {
    var settings = {
      elementFunction: function () {
        return $(this);
      },
      minval: 0,
      maxval: 0,
      lightness: 0.75,
      colorStyle: "roygbiv",
      reverseOrder: false,
    };
    if (options) {
      $.extend(settings, options);
    }

    if (!this.length) {
      return this;
    }

    if (!settings.minval && !settings.maxval) {
      var values = [];
      this.each(function () {
        values.push(valueFunction.apply($(this)));
      });
      values.sort(function (a, b) {
        return a - b;
      });
      settings.maxval = settings.reverseOrder ? values[0] : values[values.length - 1];
      settings.minval = settings.reverseOrder ? values[values.length - 1] : values[0];
    } else if (settings.reverseOrder) {
      var tmp = settings.minval;
      settings.minval = settings.maxval;
      settings.maxval = tmp;
    }

    this.each(function () {
      var $el = $(this);
      var value = valueFunction.apply($el);
      var color = computeHeatColor(value, settings.minval, settings.maxval, settings);
      var $target = settings.elementFunction.apply($el);
      if ($target && $target[0]) {
        if ($target[0].nodeType === 1) {
          $target.css("background-color", color);
        } else if ($target[0].nodeType === 3) {
          $target.css("color", color);
        }
      }
    });

    return this;
  };
})(jQuery);
