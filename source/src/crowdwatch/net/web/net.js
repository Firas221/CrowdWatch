/* Requests that always end, for every page. A server that hangs, or whose cable was pulled, does not refuse a request: a
   page without a limit waits for ever and goes on showing old figures as if they were live. */
(function () {
  // the answer, or after so many seconds an error with "lost": nobody knows whether the request arrived
  window.cwFetch = function (path, opt, seconds) {
    var stop = new AbortController(), timer = setTimeout(function () { stop.abort(); }, (seconds || 10) * 1000);
    return fetch(path, Object.assign({}, opt, { signal: stop.signal })).then(function (r) {
      // the content may stall as well, so it is read before the clock is stopped
      return r.blob().then(function (b) { clearTimeout(timer); return new Response(b.size ? b : null, { status: r.status, headers: r.headers }); });
    }).catch(function () {
      clearTimeout(timer);
      var e = new Error('The server does not answer.');
      e.lost = true;
      throw e;
    });
  };
  // Shows an answer in a box of the page. When the connection comes back, several arrive within milliseconds, a refusal among
  // them: what was said in the last 15 seconds stays to be read. ok: false for a refusal, null for "trying again", which goes
  // as soon as there is an answer; about: what the answer belongs to.
  window.cwSay = function (box, text, ok, about) {
    var now = Date.now();
    box.said = (box.said || []).filter(function (s) { return now - s.at < 15000 && s.ok !== null && s.text !== text; })
      .concat({ text: text, ok: ok, about: about, at: now }).slice(-6);
    box.textContent = '';
    box.said.forEach(function (s) {
      var line = box.appendChild(document.createElement('div'));
      if (s.ok === false) line.className = 'no';
      if (s.about) line.appendChild(document.createElement('b')).textContent = s.about + ': ';
      line.appendChild(document.createTextNode(s.text));
    });
  };
  // a number for a change, so that the server makes it once however often it is sent
  window.cwOnce = function () {
    return Array.from(crypto.getRandomValues(new Uint8Array(12)), function (x) { return ('0' + x.toString(16)).slice(-2); }).join('');
  };
})();
