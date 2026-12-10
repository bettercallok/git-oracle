// Sets the theme before the first paint, so a dark-mode user never sees a light
// flash while the app loads. A file rather than an inline script: the CSP is
// `script-src 'self'`. ThemeContext applies the same rules once React runs.
(function () {
  var theme = null;
  try {
    var stored = localStorage.getItem('gitoracle_theme');
    if (stored === 'dark' || stored === 'light') theme = stored;
  } catch { /* storage unavailable */ }
  if (!theme) {
    theme = window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
  }
  document.documentElement.setAttribute('data-theme', theme);
})();
