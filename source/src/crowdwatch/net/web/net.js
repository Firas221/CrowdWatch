/* What every page needs: requests that always end, and drawing anew without getting in the way of the person using it.
   A server that hangs, or whose cable was pulled, does not refuse a request: a page without a limit waits for ever and goes on
   showing old figures as if they were live. */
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
  // What a page shows comes in parts, each with a request of its own. Each is asked for, kept and judged by itself: when one request
  // hung or failed none of the others was shown, no SOS either, and the page said LIVE.
  //   parts    name -> { path: or a function that gives it, null when it is not needed; fits: whether an answer is what it should be;
  //            once: true if it does not change; aside: true if the page is complete without it; refusals: true if "there is no such
  //            thing" is an answer as well }
  //   get      asks for a path and gives the Response
  //   put      takes an answer: put(name, answer)
  //   changed  is called when a part has come, or has failed, after ask() has stopped waiting for it
  window.cwParts = function (parts, get, put, changed) {
    var names = Object.keys(parts), round = 0, waiting = 0;
    function path(p) { return typeof p.path === 'function' ? p.path() : p.path; }
    function askFor(name) {
      var p = parts[name], at = path(p);
      if (!at || p.once && p.good) return null;
      p.round = round;
      if (p.busy) return p.busy;
      p.asked = performance.now();
      return p.busy = get(at).then(function (r) { return r.text().then(function (t) {
        var x = t;
        try { x = JSON.parse(t); } catch (e) { /* a text */ }
        if (at !== path(p)) return;   // by now something else is wanted
        if (r.status >= (p.refusals ? 500 : 400) || !p.fits(x)) throw new Error(x && x.message || 'HTTP ' + r.status);
        put(name, x);
        p.good = new Date(); p.why = '';
      }); }).catch(function (e) { p.why = e && e.message || 'x'; }).then(function () { p.busy = null; if (!waiting) changed(); });
    }
    // judged by how long this look has been under way as well: browsers slow the clocks of a hidden page down
    function lacks(p) { return !!p.why || !!p.busy && performance.now() - p.asked > 9000; }
    return {
      // asks for what is not under way already; done when everything has come or failed, or after 1.5 seconds
      ask: function () {
        round++; waiting++;
        var late = new Promise(function (done) { setTimeout(done, 1500); });
        return Promise.race([Promise.all(names.map(askFor)), late]).then(function () { waiting--; });
      },
      // asks for what has turned out to be needed only by the answers of this round
      more: function () { names.forEach(function (n) { if (parts[n].round !== round) askFor(n); }); },
      // when a part came last, or null
      good: function (name) { return parts[name].good || null; },
      // the parts the page should have and has not, or not any more
      missing: function () { return names.filter(function (n) { return !parts[n].aside && lacks(parts[n]); }); },
      // true if none of the parts that change comes any more
      gone: function () { return names.every(function (n) { return parts[n].aside || parts[n].once || lacks(parts[n]); }); },
      // has to come again although it does not change
      forget: function (name) { parts[name].good = null; },
      // somebody else has signed in: what was refused before says nothing any more
      begin: function () { names.forEach(function (n) { parts[n].why = ''; }); }
    };
  };
  // ---- pages that draw themselves anew every few seconds
  // Never between pressing and releasing a button: it would be another button by then, and the press would do nothing. One
  // press in fifty was lost that way, on SOS too. Nor right after somebody has marked a text, to copy it.
  // By the clock of performance.now(), which nobody can set: one that is set back would keep old figures on the page.
  var NOT = -1e9, pressed = NOT, marked = NOT, later = [];
  ['pointerdown', 'keydown'].forEach(function (t) {
    document.addEventListener(t, function (e) {
      marked = NOT;
      if (t === 'pointerdown' || e.key === ' ' && !e.repeat) pressed = performance.now();
    }, true);
  });
  document.addEventListener('selectionchange', function () {
    var s = document.getSelection();
    marked = s && !s.isCollapsed ? performance.now() : NOT;
  });
  ['pointerup', 'pointercancel', 'keyup'].forEach(function (t) {
    document.addEventListener(t, function () {
      pressed = NOT;
      setTimeout(function () {   // after the click
        if (pressed !== NOT) return;
        var now = later;
        later = [];
        now.forEach(cwDraw);
      }, 100);
    }, true);
  });
  // what is typed here travels through the network for everybody in it to read
  window.cwPlain = location.protocol === 'http:' && !/^(localhost|.+\.localhost|127\..*|\[::1\])$/.test(location.hostname);
  // draws now, or when nothing is pressed any more; after 5 seconds in any case: old figures are worse than a lost press
  window.cwDraw = function (draw) {
    if (performance.now() - Math.max(pressed, marked) < 5000) { if (later.indexOf(draw) < 0) later.push(draw); } else draw();
  };
  // which control this is, to find it again among the new ones; two that do the same are the same
  function control(x) {
    if (!x || x === document.body) return '';
    var about = [].filter.call(x.attributes, function (a) { return (x.id ? /^data-of$/ : /^(data-|href$)/).test(a.name) || a.name === 'value' && x.type === 'checkbox'; })
      .map(function (a) { return '[' + a.name + '="' + CSS.escape(a.value) + '"]'; }).join('');
    if (x.id) return '#' + CSS.escape(x.id) + about;
    var form = x.form && x.form.getAttribute('data-form');
    return (form ? '[data-form="' + form + '"] ' : '') + x.tagName + about;
  }
  window.cwControl = control;
  // whether somebody has entered something here; a switch that shows the state of the server (data-act) is not a field
  function entered(x) {
    if (x.hasAttribute('data-act') || /^(range|file)$/.test(x.type)) return false;
    return x.hasAttribute('data-keep') || (x.type === 'checkbox' ? x.checked !== x.defaultChecked : x.tagName !== 'SELECT' && x.value !== x.defaultValue);
  }
  // Puts everything in "now" into "old", but leaves the field somebody is writing in, and what it stands in, where they are: a
  // field that is replaced loses the cursor, the opened list and the keyboard of a phone.
  function around(old, now, field, to) {
    var a = old.firstElementChild, b = now.firstElementChild;
    while (!a.contains(field)) a = a.nextElementSibling;
    while (!b.contains(to)) b = b.nextElementSibling;
    while (old.firstChild !== a) old.firstChild.remove();
    while (a.nextSibling) a.nextSibling.remove();
    while (now.firstChild !== b) old.insertBefore(now.firstChild, a);
    while (b.nextSibling) old.appendChild(b.nextSibling);
    if (a !== field && b !== to) { a.className = b.className; around(a, b, field, to); }
  }
  // New content for a part of the page. As long as it is about the same thing ("of"), the page goes on around the person who
  // uses it: the field they write in, what they entered, the button the keyboard is on and what was scrolled all stay. What can
  // be clicked can also be reached with Tab.
  window.cwPut = function (el, html, of) {
    var same = el.cwOf === of, f = document.activeElement, rolled = [], kept = [], asked = [], now = document.createElement('div');
    if (!same || !f || f === el || !el.contains(f)) f = null;
    var writing = f && /^(INPUT|SELECT|TEXTAREA)$/.test(f.tagName) && !/^(checkbox|range)$/.test(f.type), at = control(f);
    if (same) {
      [].forEach.call(el.querySelectorAll('[class]'), function (x) {
        if (x.scrollTop || x.scrollLeft) rolled.push([x.className, [].indexOf.call(el.getElementsByClassName(x.className), x), x.scrollTop, x.scrollLeft]);
      });
      [].forEach.call(el.querySelectorAll('input,select,textarea'), function (x) {
        if (entered(x) && !(writing && x === f)) kept.push([control(x), x.type === 'checkbox' ? x.checked : x.value]);
      });
      [].forEach.call(el.querySelectorAll('[data-act]'), function (x) { if (x.asked) asked.push([control(x), x.asked]); });
    }
    el.cwOf = of;
    now.innerHTML = html;
    [].forEach.call(now.querySelectorAll('[data-act]'), function (x) { if (x instanceof HTMLElement && x.tabIndex < 0) x.tabIndex = 0; });
    var to = writing && now.querySelector(at);
    if (to) around(el, now, f, to);
    else {
      el.textContent = '';
      while (now.firstChild) el.appendChild(now.firstChild);
    }
    kept.forEach(function (k) {
      var x = el.querySelector(k[0]);
      if (!x || to && x === f) return;
      if (x.type === 'checkbox') x.checked = k[1];
      else if (x.tagName !== 'SELECT' || [].some.call(x.options, function (o) { return o.value === k[1]; })) x.value = k[1];
    });
    // whoever reads what a button asks still has to find the question on it afterwards
    asked.forEach(function (q) {
      q[1].end();
      var x = el.querySelector(q[0]);
      if (x) ask(x, q[1].question, q[1].seen, q[1].until);
    });
    rolled.forEach(function (r) { var x = el.getElementsByClassName(r[0])[r[1]]; if (x) { x.scrollTop = r[2]; x.scrollLeft = r[3]; } });
    if (f && !to) f = el.querySelector(at);
    if (f && !to) f.focus({ preventScroll: true });
  };
  // The second click of a double click is the same wish as the first, not another SOS; also when the first has closed a dialog
  // and the second meets what was behind it. Buttons that count (data-many) take each.
  document.addEventListener('click', function (e) {
    var x = e.detail > 1 && e.target.closest && e.target.closest('button,a,[data-act]');
    if (x && !x.hasAttribute('data-many')) { e.preventDefault(); e.stopImmediatePropagation(); }
  }, true);
  // Every press on a button counts, also if the browser sends no click for it. Some phones take a finger that rests on a button
  // for something else (a menu, marking a text), and people in trouble press long, with a finger that slips; Safari sends none
  // if the text of the button was renewed meanwhile. Whoever slides off the button before letting go has changed their mind.
  var press = null, released = null, made = null;
  function pressable(e) { return button(e.target); }
  function button(x) { return x && x.closest && x.closest('button,[data-act]'); }
  document.addEventListener('pointerdown', function (e) { press = { on: e.button === 0 && pressable(e), touch: e.pointerType === 'touch', clicked: false }; }, true);
  document.addEventListener('contextmenu', function (e) { if (press && press.on && press.touch) e.preventDefault(); });
  document.addEventListener('pointerup', function (e) {
    var it = released = press;
    press = null;
    if (!it || !it.on || button(document.elementFromPoint(e.clientX, e.clientY)) !== it.on) return;
    setTimeout(function () {
      if (it.clicked || !it.on.isConnected) return;
      made = { on: it.on, until: performance.now() + 700 };
      it.on.click();
    }, 150);
  }, true);
  window.addEventListener('click', function (e) {
    if (!e.isTrusted) return;
    if (released) released.clicked = true;
    if (made && made.on === pressable(e) && performance.now() < made.until) { e.preventDefault(); e.stopImmediatePropagation(); }   // it came after all
  }, true);
  // Asks in the button itself whether it is meant. The browser's own question box can be switched off; then it says "no" by
  // itself, and nothing happens, without a word.
  // seen: what the question is about, for the server: it does nothing if that has changed when the answer comes.
  // Gives null at the first press; { seen } of the first at the second, if it comes within 10 seconds.
  window.cwSure = function (b, question, seen) {
    var before = b.asked;
    if (before) before.end();
    if (before && before.question === question) return { seen: before.seen };
    ask(b, question, seen || '', performance.now() + 10000);
    return null;
  };
  function ask(b, question, seen, until) {
    var label = b.textContent, late = setTimeout(end, until - performance.now());
    function end() { clearTimeout(late); b.asked = null; b.textContent = label; }
    b.asked = { question: question, seen: seen, until: until, end: end };
    b.textContent = question;
  }
  // So is the same change again while the first is still under way: both get the one answer.
  var underWay = {};
  window.cwSingle = function (change, send) {
    if (!underWay[change]) {
      var end = function () { delete underWay[change]; };
      underWay[change] = send();
      underWay[change].then(end, end);
    }
    return underWay[change];
  };
  // Enter or the space bar on something that is not a button of its own (a row of a table, a tile) works as a click
  document.addEventListener('keydown', function (e) {
    var x = e.target;
    if ((e.key === 'Enter' || e.key === ' ') && x.hasAttribute && x.hasAttribute('data-act') && !/^(BUTTON|A|INPUT|SELECT|TEXTAREA)$/.test(x.tagName)) { e.preventDefault(); x.click(); }
  });
  // Shows an answer in a box of the page. When the connection comes back, several arrive within milliseconds, a refusal among
  // them: an answer can be read for 15 seconds, a refusal for a minute. ok: false for a refusal, null for "trying again", which
  // goes as soon as there is an answer; about: what the answer belongs to. Without a text: only takes away what is over.
  window.cwSay = function (box, text, ok, about) {
    var now = performance.now(), before = box.said || [];
    box.said = before.filter(function (s) { return now < s.until && (!text || s.ok !== null && s.text !== text); });
    if (!text && box.said.length === before.length) return;
    if (text) box.said = box.said.concat({ text: text, ok: ok, about: about, until: now + (ok === false ? 60000 : 15000) }).slice(-6);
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
