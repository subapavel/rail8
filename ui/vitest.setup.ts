// Unit tests use English UI copy. Language-selection tests supply their own preferences.
if (typeof navigator !== 'undefined') {
  Object.defineProperties(navigator, {
    language: { configurable: true, value: 'en-US' },
    languages: { configurable: true, value: Object.freeze(['en-US']) },
  });
}
