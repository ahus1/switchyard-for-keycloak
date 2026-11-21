"use strict";

// The rule passes a null detail, which markdownlint 0.40 rejects with an exception instead of reporting the line.
const rule = require("markdownlint-rule-max-one-sentence-per-line");

module.exports = {
  ...rule,
  "function": (params, onError) => rule.function(params, (error) => onError({ ...error, "detail": error.detail ?? undefined }))
};
