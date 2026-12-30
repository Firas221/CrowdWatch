/* Watches over the loading of a page. If one of the page's own files never came, it looked as always, and nothing that was pressed
   did anything: a console without an SOS, "Send for help" without a word. So the page says that it is not complete, and loads again
   by itself until it is. This stands in the page and not beside it (WatchedPage): a file of its own could hang as well. */
(function () {
  var again = 0, asking = false, words = [
    ['ltr', 'NOT READY YET: this page is not complete, and nothing you press here works. It loads again by itself. If it is urgent, use the radio or ask the staff.'],
    ['rtl', 'غير جاهزة بعد: لم يكتمل تحميل هذه الصفحة، ولن يعمل أي زر فيها. سيُعاد تحميلها تلقائياً. إن كان الأمر عاجلاً فاستخدم اللاسلكي أو اسأل الموظفين.']];
  try { again = +sessionStorage.getItem('cwAgain') || 0; } catch (e) { /* private window */ }
  function keep(n) { try { sessionStorage.setItem('cwAgain', n); } catch (e) { /* private window */ } }
  // What somebody has typed already is there again afterwards; no password.
  function fields() {
    return [].filter.call(document.querySelectorAll('input,select,textarea'), function (x) { return x.id && !/^(password|file|checkbox|radio)$/.test(x.type); });
  }
  function take() {
    var typed = {};
    fields().forEach(function (x) { if (x.value) typed[x.id] = x.value; });
    try { sessionStorage.setItem('cwTyped', JSON.stringify(typed)); } catch (e) { /* private window */ }
  }
  function putBack() {
    var typed = {};
    try { typed = JSON.parse(sessionStorage.getItem('cwTyped')) || {}; sessionStorage.removeItem('cwTyped'); } catch (e) { /* private window */ }
    fields().forEach(function (x) { if (!x.value && typed[x.id]) x.value = typed[x.id]; });
  }
  function look() {
    var bar = document.getElementById('boot');
    if (window.cwReady) {   // set by the page's own script, at its end
      keep(0);
      putBack();
      if (bar) bar.remove();
      return;
    }
    setTimeout(look, 250);
    // since when nothing has come any more: a network that is only slow gets twice as long each time
    var still = performance.now() - performance.getEntriesByType('resource').reduce(function (t, r) { return Math.max(t, r.responseEnd); }, 0);
    if (still > 3000 && !bar && document.body) {
      bar = document.createElement('div');
      bar.id = 'boot';
      bar.setAttribute('role', 'alert');
      bar.style.cssText = 'position:sticky;top:0;z-index:99;padding:10px 16px;background:#b00020;color:#fff;font:700 16px system-ui,Tahoma,sans-serif';
      words.forEach(function (w) { var p = document.createElement('div'); p.dir = w[0]; p.textContent = w[1]; bar.appendChild(p); });
      document.body.insertBefore(bar, document.body.firstChild);
    }
    if (asking || still < Math.min(6000 * Math.pow(2, again), 120000)) return;
    asking = true;
    // only when the server answers: the browser's error page would stay where nobody is there to press anything
    var stop = new AbortController(), late = setTimeout(function () { stop.abort(); }, 8000);
    fetch(location.href, { cache: 'no-store', signal: stop.signal }).then(function (r) {
      if (!r.ok || window.cwReady) return;
      keep(again + 1);
      take();
      location.reload();
    }).catch(function () { /* it does not: the page stays, and says so */ }).then(function () { clearTimeout(late); asking = false; });
  }
  setTimeout(look, 250);
})();
