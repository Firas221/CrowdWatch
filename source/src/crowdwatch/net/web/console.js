/* CrowdWatch web console. Plain JavaScript, no libraries, works offline.
   It polls the server's /api endpoints every 3 seconds and draws everything in the browser. */
(function () {
  'use strict';
  var POLL_MS = 3000, HISTORY = 20, CHART_MIN = 60;
  var $ = function (id) { return document.getElementById(id); };
  var store = {
    get: function (k) { try { return localStorage.getItem('cw.' + k); } catch (e) { return null; } },
    set: function (k, v) { try { if (v == null) localStorage.removeItem('cw.' + k); else localStorage.setItem('cw.' + k, v); } catch (e) { /* private window */ } }
  };
  var S = {
    key: store.get('key') || '', officer: store.get('officer') || '', view: store.get('view') || 'overview',
    token: store.get('token') || '', role: store.get('role') || '', logins: null, users: null, audit: null, userMode: false,   // as the page is before anybody has said more
    rep: null, rp: null, sitesData: null, ed: null, msgs: {}, photoUrl: {}, privacy: null, ownCalls: [],
    ov: null, areas: [], incidents: [], alerts: [], units: [], venue: null, state: 'LIVE', missing: [],
    said: null, file: null,   // the overview and the venue as the server has said them last; ov and venue may be stand-ins
    hist: { people: [], high: [], open: [], avail: [], review: [] }, series: {}, seeded: {}, top: [],
    sel: null, detail: null, alertFilter: 'ALL', incFilter: 'OPEN', zone: '', preview: null, lost: [], signs: [],
    layout: null, mapUrl: null, planMode: store.get('planMode') || 'map',
    seenAlert: store.get('seenAlert') || '', timer: null
  };

  // ---------- helpers ----------
  function esc(s) { return s == null ? '' : String(s).replace(/[&<>"']/g, function (c) { return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]; }); }
  // what somebody typed: never translated, and in its own direction (an English report on the Arabic screen, or the reverse)
  // what somebody typed is never translated; what stands where it was erased is the server's
  function said(s) { return '<span class="' + (/^(\[erased on resolve\]|\(erased on request\))$/.test(s) ? 'srv' : 'no-i18n') + '" dir="auto">' + esc(s) + '</span>'; }
  function fmt(n) { return n == null ? '-' : Number(n).toLocaleString('en-US'); }
  function pct(a) { return a.capacity > 0 ? Math.round(a.occupancy * 100 / a.capacity) : 0; }
  function icon(d, size, sw) { return '<svg width="' + (size || 18) + '" height="' + (size || 18) + '" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="' + (sw || 2.2) + '" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="' + d + '"/></svg>'; }
  var I = {
    overview: 'M3 3h7v7H3zM14 3h7v7h-7zM14 14h7v7h-7zM3 14h7v7H3z',
    areas: 'M12 2l9 5v10l-9 5-9-5V7zM12 22V12M21 7l-9 5-9-5',
    incidents: 'M12 9v4M12 17h.01M10.3 3.9L1.8 18a2 2 0 0 0 1.7 3h17a2 2 0 0 0 1.7-3L13.7 3.9a2 2 0 0 0-3.4 0z',
    units: 'M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2M9 11a4 4 0 1 0 0-8 4 4 0 0 0 0 8zM22 21v-2a4 4 0 0 0-3-3.9M16 3.1a4 4 0 0 1 0 7.8',
    emergency: 'M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4M16 17l5-5-5-5M21 12H9',
    alerts: 'M18 8a6 6 0 1 0-12 0c0 7-3 9-3 9h18s-3-2-3-9M13.7 21a2 2 0 0 1-3.4 0',
    settings: 'M12 15a3 3 0 1 0 0-6 3 3 0 0 0 0 6zM4 12h2M18 12h2M12 4v2M12 18v2M6.3 6.3l1.4 1.4M16.3 16.3l1.4 1.4M6.3 17.7l1.4-1.4M16.3 7.7l1.4-1.4',
    plus: 'M12 5v14M5 12h14', check: 'M20 6L9 17l-5-5', people: 'M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2M9 11a4 4 0 1 0 0-8 4 4 0 0 0 0 8z',
    review: 'M9 11l3 3L22 4M21 12v7a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h11', chev: 'M9 6l6 6-6 6',
    trend: 'M3 17l6-6 4 4 8-8M14 7h7v7',
    lost: 'M11 4a7 7 0 1 0 0 14 7 7 0 0 0 0-14zM21 21l-5-5M11 8v3l2 2',
    sign: 'M3 11l18-5v12L3 13v-2zM11.6 16.8a3 3 0 1 1-5.8-1.6',
    reports: 'M4 20V10M10 20V4M16 20v-8M22 20H2', replay: 'M3 12a9 9 0 1 0 3-6.7L3 8M3 3v5h5M12 8v4l3 2', sites: 'M3 21h18M5 21V7l7-4 7 4v14M9 21v-6h6v6',
    editor: 'M12 20h9M16.5 3.5a2.1 2.1 0 1 1 3 3L7 19l-4 1 1-4z', heat: 'M14 14.8V4a2 2 0 1 0-4 0v10.8a4 4 0 1 0 4 0z', radio: 'M4.9 19.1a10 10 0 0 1 0-14.2M19.1 4.9a10 10 0 0 1 0 14.2M8.5 15.5a5 5 0 0 1 0-7M15.5 8.5a5 5 0 0 1 0 7M12 12h.01'
  };
  var LEVELS = ['LOW', 'MODERATE', 'HIGH', 'CRITICAL'];
  var PRI = { CRITICAL: 'CRITICAL', HIGH: 'HIGH', NORMAL: 'NORMAL', LOW: 'MODERATE' };
  var STATUS = { WAITING: 'MODERATE', ASSIGNED: 'NORMAL', ON_SCENE: 'VIOLET', RESOLVED: 'LOW' };
  var USTAT = { AVAILABLE: 'LOW', BUSY: 'NORMAL', OFF_DUTY: 'GRAY', UNREACHABLE: 'CRITICAL' };
  var AKIND = { CROWD: ['HIGH', I.areas], TREND: ['VIOLET', I.trend], CLEARED: ['LOW', I.check], NO_UNIT: ['CRITICAL', I.units], ESCALATED: ['CRITICAL', I.incidents],
    SYSTEM: ['GRAY', I.settings], AUTO_DISPATCH: ['NORMAL', I.radio], SUPERVISION: ['CRITICAL', I.review], NO_ACK: ['MODERATE', I.radio], SOS: ['CRITICAL', I.incidents],
    EVACUATION: ['HIGH', I.emergency], BROADCAST: ['NORMAL', I.radio], DELIVERY: ['MODERATE', I.radio],
    SENSOR: ['GRAY', I.trend], FOLLOW_UP: ['MODERATE', I.units], FLOW: ['HIGH', I.areas], REPOSITION: ['NORMAL', I.units], EVENT: ['VIOLET', I.alerts],
    PROPOSAL: ['CRITICAL', I.emergency], ALARM: ['CRITICAL', I.incidents], LOST: ['VIOLET', I.lost], SHIFT: ['NORMAL', I.units], ANNOUNCE: ['MODERATE', I.sign],
    HEAT: ['MODERATE', I.trend], MESSAGE: ['NORMAL', I.radio], BATTERY: ['MODERATE', I.radio], NOTIFY: ['NORMAL', I.radio], VISITOR: ['CRITICAL', I.lost] };
  function cssVar(n) { return getComputedStyle(document.body).getPropertyValue('--' + n).trim(); }
  function pill(k, text) { return '<span class="pill k-' + k + '">' + esc(text) + '</span>'; }
  // a text for the browser's own question boxes, which the page translation does not reach
  function T(s) { return window.cwT ? window.cwT(s) : s; }
  function initials(name) { var p = String(name || '?').trim().split(/\s+/); return (p[0][0] + (p.length > 1 ? p[p.length - 1][0] : (p[0][1] || ''))).toUpperCase(); }
  function alertTime(a) { return String(a.time).substring(11, 19); }

  // ---------- server ----------
  // the sign-in of this browser: a session token (personal login) or the control key
  function auth() {
    var h = {};
    if (S.token) h.Authorization = 'Bearer ' + S.token;
    else if (S.key) h['X-Api-Key'] = S.key;
    return h;
  }
  var RANK = { OPERATOR: 1, OFFICER: 2, ADMIN: 3 };
  // true if this browser's user has at least the role (the control key counts as ADMIN)
  function can(role) { return !S.token || (RANK[S.role] || 0) >= RANK[role]; }
  // a request marked as background refresh does not keep the session open; the first request after
  // the user touches the page (or any change they send) counts as activity
  var touched = true;
  ['pointerdown', 'keydown', 'wheel', 'touchstart'].forEach(function (t) { document.addEventListener(t, function () { touched = true; }, { capture: true, passive: true }); });
  function api(path, form, seconds) {
    if (form) form = Object.assign({ once: cwOnce() }, form);
    var tries = 0;
    function go() {
      return ask(path, form, seconds || (!form ? 20 : form.photo ? 40 : 12)).catch(function (e) {
        // the change may be made and only its answer lost: with the same number the server does not make it twice
        if (!form || !e.lost) throw e;
        if (++tries > 2) throw Object.assign(e, { message: 'NOT CONFIRMED: the server does not answer. Look whether it was done before you repeat it.' });
        toast('No answer yet: trying again...', 'bad wait');
        return new Promise(function (ok) { setTimeout(ok, 1500); }).then(go);
      });
    }
    return go();
  }
  function ask(path, form, seconds) {
    return request(path, form, seconds).then(function (r) { return r.text(); }).then(function (t) { try { return JSON.parse(t); } catch (x) { return { ok: false, message: t }; } });
  }
  function request(path, form, seconds) {
    var opt = { headers: auth() };
    if (!form && !touched) opt.headers['X-Background'] = '1';
    touched = false;
    if (form) {
      opt.method = 'POST';
      opt.headers['Content-Type'] = 'application/x-www-form-urlencoded';
      var p = new URLSearchParams();
      Object.keys(form).forEach(function (k) { if (form[k] != null) p.append(k, form[k]); });
      opt.body = p.toString();
    }
    return cwFetch(path, opt, seconds).then(function (r) {
      if (r.status === 401) { var e = new Error(S.token ? 'Your session has ended (it ends after a while without activity) - please sign in again.' : 'The control key is missing or wrong.'); e.auth = true; throw e; }
      if (r.status === 429) throw new Error('The server says: too many requests.');
      return r;
    });
  }
  function act(path, form, after) {
    form = form || {};
    if (form.officer === undefined) form.officer = S.officer;
    return cwSingle(path + JSON.stringify(form), function () {
      return api(path, form).then(function (r) {
        toast(r.message || (r.ok ? 'Done.' : 'Refused.'), r.ok ? 'good' : 'bad');
        if (r.ok && after) after(r);
        poll();
        return r;
      }).catch(fail);
    });
  }
  function fail(e) {
    if (e && e.auth) { if (S.token) lock(); else { ring(false); logout(e.message); } return; }
    toast(e && e.message ? e.message : 'The server cannot be reached.', 'bad');
  }

  // ---------- what the page shows, part by part ----------
  function list(x) { return Array.isArray(x); }
  function atEmergency() { return S.view === 'emergency' && (S.zone || S.ov && S.ov.evacuation); }
  function chartOf(k) {   // what was counted before the page was opened, for the three busiest areas; asked for at most three times
    return { aside: true, fits: function (x) { return x.ok; }, path: function () { var id = S.top[k]; return id && !(S.seeded[id] >= 3) ? '/api/readings?area=' + encodeURIComponent(id) : null; } };
  }
  var PARTS = {
    ov: { path: '/api/overview', fits: function (x) { return x && x.levels; } },
    areas: { path: '/api/areas', fits: list }, incidents: { path: '/api/incidents', fits: list }, alerts: { path: '/api/alerts', fits: list },
    units: { path: '/api/units', fits: list }, lost: { path: '/api/lost', fits: list }, signs: { path: '/api/announcements', fits: list },
    file: { path: '/api/venue', once: true, fits: function (x) { return x && list(x.areas); } },
    layout: { path: '/api/layout', once: true, aside: true, fits: function (x) { return x && list(x.places); } },
    preview: { aside: true, fits: function (x) { return x && list(x.rows); }, path: function () {
      return atEmergency() || S.ov && S.ov.evacuation && !S.preview ? '/api/evacuation?zone=' + encodeURIComponent(S.zone || '') : null; } },
    detail: { aside: true, refusals: true, fits: function (x) { return x && 'ok' in x; }, path: function () { return S.sel == null ? null : '/api/incident?id=' + S.sel; } },
    msgs: { aside: true, fits: list, path: function () { return S.sel == null ? null : '/api/messages?incident=' + S.sel; } },
    sites: { aside: true, fits: list, path: function () { return S.view === 'sites' ? '/api/sites' : null; } },
    chart0: chartOf(0), chart1: chartOf(1), chart2: chartOf(2)
  };
  var CALLED = { ov: 'evacuations, dangers and the officer', areas: 'areas', incidents: 'incidents', alerts: 'alerts', units: 'units', lost: 'lost persons', signs: 'public messages', file: 'venue settings' };
  function put(name, x) {
    if (name === 'ov') {
      // another venue file is in use: other places, and the drawing of the one before must not stay under them
      if (S.said && S.said.layout !== x.layout) { LOOK.forget('file'); LOOK.forget('layout'); S.file = S.layout = S.mapUrl = S.preview = null; }
      S.said = x;
      listenTo(name, x.proposals.concat(x.evacuations).map(function (e) { return e.zone + (e.time || e.since); }));
    } else if (name === 'file') S.file = x;
    else if (name === 'layout') { S.layout = x; S.mapUrl = null; if (x.map && x.image) loadMap(x); }
    else if (name === 'preview') S.preview = x;
    else if (name === 'detail') S.detail = x;
    else if (name === 'msgs') S.msgs['i' + S.sel] = x;
    else if (name === 'sites') S.sitesData = x;
    else if (/^chart/.test(name)) seedChart(S.top[name.charAt(5)], x);
    else {
      S[name] = x;
      if (name === 'alerts') listen();
      if (name === 'incidents') listenTo(name, x.filter(function (i) { return i.category === 'SOS'; }).map(function (i) { return i.id; }));
    }
  }
  var LOOK = cwParts(PARTS, function (path) {
    var token = S.token, key = S.key;
    return request(path, null, 8).catch(function (e) {
      // several come back at once when a session ends: the first one ends it here
      if (e.auth && token === S.token && key === S.key) fail(e);
      throw e;
    });
  }, put, function () { if (!$('app').hidden) { judge(); render(); } });

  // old or missing figures must never look like live ones
  function judge() {
    var before = deaf();
    S.missing = LOOK.missing();
    S.state = LOOK.gone() ? 'OFFLINE' : S.missing.length ? 'PARTLY LIVE' : 'LIVE';
    if (deaf() > before) ring(false);
  }
  // how many of the parts are missing that an SOS or an evacuation is seen in
  function deaf() { return S.missing.filter(function (n) { return n === 'ov' || n === 'incidents' || n === 'alerts'; }).length; }
  function poll() {
    judge();
    if (S.state === 'OFFLINE') cwDraw(renderChrome);
    LOOK.ask().then(function () {
      if ($('app').hidden) return;
      judge();
      compose();
      if (LOOK.good('ov') && LOOK.good('areas') && !/ov|areas/.test(S.missing.join())) record();
      ringAgain();
      render();
      LOOK.more();
    });
  }
  // As long as the overview does not come, the page works out itself what the other parts say about it. What only the overview knows
  // stays as it was said last; the banner names it.
  function compose() {
    if (S.state === 'OFFLINE' && S.ov) return;
    var good = Object.keys(CALLED).map(LOOK.good).filter(Boolean);
    if (!good.length) return;
    S.venue = S.file || { standIn: true, name: S.said ? S.said.venue : 'CrowdWatch', fireZones: [], categories: [], thresholds: [50, 75, 90], rules: { lostWiden: '?' },
      areas: S.areas.length ? S.areas.map(function (a) { return a.id; }) : S.layout ? S.layout.places.concat(S.layout.staffOnly || []) : [],
      sectors: S.areas.map(function (a) { return a.sector; }).filter(function (s, k, all) { return all.indexOf(s) === k; }) };
    if (LOOK.good('ov') && S.missing.indexOf('ov') < 0) { S.ov = S.said; return; }
    var o = Object.assign({ venue: S.venue.name, officer: null, officerStatus: 'not known', automation: null, evacuations: [], evacuation: null, dangers: [], proposals: [], archived: null, lost: 0,
      dangerState: 'not known' }, S.said, { standIn: true });   // with such a sign the server ends no evacuation: whoever presses has not seen it
    var n = function (list, fits) { return list.filter(fits).length; }, is = function (field, value) { return function (x) { return x[field] === value; }; };
    var sum = function (field) { return S.areas.reduce(function (all, a) { return all + a[field]; }, 0); };
    o.now = new Date(Math.max.apply(null, good)).toTimeString().substring(0, 8);
    o.people = sum('occupancy'); o.capacity = sum('capacity');
    o.levels = {};
    LEVELS.forEach(function (l) { o.levels[l] = n(S.areas, is('level', l)); });
    o.incidents = { open: S.incidents.length, waiting: n(S.incidents, is('status', 'WAITING')), unacknowledged: n(S.incidents, function (i) { return i.status === 'ASSIGNED' && !i.acknowledged; }) };
    ['CRITICAL', 'HIGH', 'NORMAL', 'LOW'].forEach(function (p) { o.incidents[p] = n(S.incidents, is('priority', p)); });
    o.review = n(S.incidents, is('review', true));
    o.units = { total: S.units.length, online: n(S.units, is('online', true)), silent: n(S.units, is('silent', true)) };
    ['BUSY', 'OFF_DUTY', 'UNREACHABLE'].forEach(function (s) { o.units[s] = n(S.units, is('status', s)); });
    o.units.calledForHelp = n(S.units, function (u) { return u.status === 'AVAILABLE' && u.call; });
    o.units.AVAILABLE = n(S.units, is('status', 'AVAILABLE')) - o.units.calledForHelp;
    o.lost = n(S.lost, function (l) { return !l.found; });
    if (LOOK.good('areas')) {
      o.evacuation = S.areas.filter(function (a) { return a.evacuating; }).map(function (a) { return a.id; }).join(', ') || null;
      o.dangers = S.areas.filter(function (a) { return a.danger; }).map(function (a) { return { area: a.id, to: '', why: a.danger, danger: a.keepOut, by: '', since: '' }; });
    }
    S.ov = o;
  }
  // what a list says that is empty: "none" only if the server has said so
  function none(part, text) { return '<div class="empty">' + (LOOK.good(part) ? text : 'Not known: the server has not said it yet.') + '</div>'; }
  // The venue drawing (the image needs the key, so it is loaded as a blob). Nobody waits for it: when its connection hung, the
  // console showed nothing at all, no SOS either. The next look puts it on the page; one that does not come is asked for again
  function loadMap(l) {
    return cwFetch('/api/map', { headers: auth() }, 120).then(function (r) { return r.ok ? r.blob() : null; }).then(function (b) { if (b && S.layout === l) S.mapUrl = URL.createObjectURL(b); })
      .catch(function () { setTimeout(function () { if (S.layout === l) loadMap(l); }, 30000); });
  }
  // the zone just decided on is no longer a preview; the choice box would otherwise keep showing it
  function showLivePlan() { S.zone = ''; S.preview = null; if ($('eZone')) $('eZone').value = ''; }
  function loadPreview() {
    return api('/api/evacuation?zone=' + encodeURIComponent(S.zone || '')).then(function (p) { S.preview = p; });
  }

  // ---------- history for sparklines, deltas and the chart ----------
  function push(arr, v) { arr.push(v); if (arr.length > HISTORY) arr.shift(); }
  function record() {
    var o = S.ov, now = Date.now();
    push(S.hist.people, o.people);
    push(S.hist.high, o.levels.HIGH + o.levels.CRITICAL);
    push(S.hist.open, o.incidents.open);
    push(S.hist.avail, o.units.AVAILABLE);
    push(S.hist.review, o.review);
    S.areas.forEach(function (a) {
      var s = S.series[a.id] || (S.series[a.id] = []);
      s.push({ t: now, p: pct(a) });
      while (s.length && s[0].t < now - CHART_MIN * 60000) s.shift();
    });
    var by = S.areas.slice().sort(function (x, y) { return pct(y) - pct(x) || (x.id < y.id ? -1 : 1); });
    S.top = by.slice(0, 3).map(function (a) { return a.id; });
  }
  function seedChart(id, r) {
    S.seeded[id] = 3;
    var now = Date.now(), old = r.readings.map(function (x) { return { t: now - x.s * 1000, p: r.capacity > 0 ? Math.round(x.n * 100 / r.capacity) : 0 }; })
      .filter(function (x) { return x.t > now - CHART_MIN * 60000; });
    var cur = S.series[id] || [];
    var first = cur.length ? cur[0].t : now + 1;
    S.series[id] = old.filter(function (x) { return x.t < first; }).sort(function (a, b) { return a.t - b.t; }).concat(cur);
  }
  function spark(vals) {
    if (vals.length < 2) vals = [vals[0] || 0, vals[0] || 0];
    var mx = Math.max.apply(null, vals), mn = Math.min.apply(null, vals);
    return vals.map(function (v, k) { return Math.round(k * 120 / (vals.length - 1)) + ',' + Math.round(30 - (v - mn) * 26 / Math.max(1, mx - mn)); }).join(' ');
  }
  function delta(arr, unit) {
    if (arr.length < 2) return 'live';
    var d = arr[arr.length - 1] - arr[0];
    if (unit === '%' && arr[0] > 0) { var p = Math.round(d * 100 / arr[0]); return p === 0 ? 'steady' : (p > 0 ? '+' : '') + p + '%'; }
    return d === 0 ? 'steady' : (d > 0 ? '+' : '') + d;
  }

  // ---------- sound: an SOS must be heard, also by somebody who is not looking at the screen ----------
  var URGENT = ['SOS', 'ALARM', 'PROPOSAL', 'EVACUATION', 'SUPERVISION', 'NO_ACK', 'DELIVERY', 'VISITOR'], audio = null, heard = null;
  function muted() { return store.get('mute') === '1'; }
  // a browser allows sound only after a click or a key: until then the button in the header asks for one
  function wake() {
    try { audio = audio || new AudioContext(); if (audio.state !== 'running') audio.resume().then(soundLabel, function () { }); } catch (e) { }
    soundLabel();
  }
  ['pointerdown', 'keydown'].forEach(function (t) { document.addEventListener(t, wake, { capture: true, passive: true }); });
  function ring(high) {
    if (muted() || !audio || audio.state !== 'running') return;
    [0, 0.25, 0.5].forEach(function (at) {
      var o = audio.createOscillator(), g = audio.createGain(), t = audio.currentTime + at;
      o.frequency.value = high ? 880 : 440; g.gain.value = 0.3;
      o.connect(g); g.connect(audio.destination); o.start(t); o.stop(t + 0.16);
    });
  }
  // rings for urgent alerts that came since the last look (the list has the newest first)
  function listen() { if (urgentSince(S.alerts).length) ring(true); }
  // and as long as the alerts do not come: for a new SOS among the incidents, and for an evacuation that is proposed or has begun
  var known = {};
  function listenTo(part, now) {
    if (known[part] && S.missing.indexOf('alerts') >= 0 && now.some(function (x) { return known[part].indexOf(x) < 0; })) ring(true);
    known[part] = now;
  }
  function urgentSince(alerts) {
    var mark = function (a) { return a.time + a.kind + a.ref; }, last = alerts.findIndex(function (a) { return mark(a) === heard; });
    var fresh = heard === null ? [] : last < 0 ? alerts : alerts.slice(0, last);
    heard = alerts.length ? mark(alerts[0]) : '';
    return fresh.filter(function (a) { return URGENT.indexOf(a.kind) >= 0; });
  }
  // with the sound on the icon is enough; the words show when an SOS would not be heard
  function soundLabel() {
    var on = !muted() && audio && audio.state === 'running';
    $('soundLabel').textContent = on ? 'Sound on' : muted() ? 'Sound off' : 'Click for sound';
    $('soundBtn').classList.toggle('silent', !on);
  }

  // ---------- chrome: header, banners, navigation ----------
  function renderChrome() {
    var o = S.ov;
    $('live').className = 'live' + (S.state === 'LIVE' ? '' : ' off');
    soundLabel();
    $('liveText').textContent = S.state !== 'LIVE' ? S.state : o ? 'LIVE ' + o.now.substring(0, 5) : 'CONNECTING';
    if (!o) { cwPut($('banners'), S.state === 'OFFLINE' ? '<div class="banner evac"><span>The server is not answering. Trying again.</span></div>' : ''); return; }
    $('venueName').textContent = o.venue;
    document.title = 'CrowdWatch - ' + o.venue;
    $('officerName').innerHTML = esc((S.token ? '' : 'Officer ') + S.officer) + (S.token ? '<span class="role-tag">' + esc(S.role) + '</span>' : '');
    $('avatar').textContent = initials(S.officer);
    var st = $('officerState');
    var mine = o.officer && o.officer.toLowerCase() === S.officer.toLowerCase();
    st.textContent = o.standIn && !o.officer ? 'Officer on watch: not known' : o.overdue ? 'Check-in OVERDUE - click to check in' : mine ? 'On watch - ' + shortStatus(o.officerStatus) : 'On watch: ' + o.officer;
    st.className = 'officer-state' + (o.overdue ? ' bad' : '');
    var fresh = S.alerts.filter(function (a) { return a.time > S.seenAlert; }).length;
    $('bellCount').hidden = fresh === 0;
    $('bellCount').textContent = fresh > 99 ? '99+' : fresh;
    var b = '';
    if (S.state === 'OFFLINE') b += '<div class="banner evac"><span>The server is not answering. The figures below are from ' + esc(o.now.substring(0, 5)) + '.</span>'
      + (/^https?:\/\//.test(o.standby || '') ? '<a href="' + esc(o.standby) + '" target="_blank" rel="noopener">Open the standby server</a>' : '') + '</div>';
    else if (S.missing.length) b += '<div class="banner evac"><span><b>NOT EVERYTHING IS SHOWN.</b> <span>The server does not say:</span> ' + S.missing.map(function (n) {
      var last = LOOK.good(n);
      return '<b>' + CALLED[n] + '</b>' + (last && !PARTS[n].once ? ' <span>(the last time at ' + last.toTimeString().substring(0, 5) + ')</span>' : '');
    }).join(', ') + '. <span>' + (/incidents.*alerts/.test(S.missing.join()) ? 'An SOS would not be shown here: listen to the radio.' : 'Everything else is live. Trying again.') + '</span></span></div>';
    if (o.paused) b += '<div class="banner sup">' + icon(I.review, 18) + '<span class="srv">NO CHANGES ARE TAKEN: ' + esc(o.paused) + '</span>' + (o.mayGoOn && can('OFFICER') ? '<button data-act="goon">Go on anyway</button>' : '') + '</div>';
    if (o.notSaved) b += '<div class="banner sup">' + icon(I.review, 18) + '<span>NOT SAVED: ' + esc(o.notSaved) + '</span></div>';
    if (o.noBackup) b += '<div class="banner down">' + icon(I.review, 18) + '<span>NO BACKUP: ' + esc(o.noBackup) + '</span></div>';
    // an SOS stays in sight on every page until somebody is there; "1" beside "Incidents" was easily missed
    openCalls().forEach(function (i) {
      b += '<div class="banner sup">' + icon(I.incidents, 18, 2.4) + '<span><b>SOS I' + i.id + '</b> <span>at</span> <b class="no-i18n">' + esc(i.area) + '</b> - <span>'
        + (i.unit ? esc(i.unit) + (i.acknowledged ? ' is on the way' : ' was sent and has not answered yet') : 'NOBODY IS ON THE WAY') + '</span></span><button data-act="call" data-arg="' + i.id + '">Open case</button></div>';
    });
    if (o.evacuation) b += '<div class="banner evac">' + icon(I.emergency, 18) + '<span>EVACUATION of ' + esc(o.evacuation) + ' in progress. Public routes avoid the zone.</span><button data-act="go" data-arg="emergency">Open plan</button></div>';
    if (dangers().length) b += '<div class="banner ' + (dangers().some(function (d) { return d.danger; }) ? 'sup' : 'down') + '">' + icon(I.review, 18) + '<span>Nobody is led through: <span class="no-i18n">' + esc(dangers().map(dangerName).join(', ')) + '</span></span><button data-act="go" data-arg="emergency">Show</button></div>';
    proposals().forEach(function (p) {
      b += '<div class="banner sup">' + icon(I.emergency, 18) + '<span class="srv">EVACUATION PROPOSED for ' + esc(p.zone) + ': ' + esc(p.reason) + '. You decide.</span>' + proposalButtons(p) + '</div>';
    });
    if (o.drill) b += '<div class="banner drill">' + icon(I.review, 18) + '<span><b>DRILL</b> - training server: nothing here is real, nothing is saved, the real venue is not affected.</span></div>';
    if (o.overdue) b += '<div class="banner sup">' + icon(I.review, 18) + '<span>' + esc(o.officer ? 'Officer check-in is OVERDUE: ' + o.officerStatus : 'No security officer is on watch.') + '</span><button data-act="checkin">Check in now</button></div>';
    cwPut($('banners'), b);
    var nav = [['overview', 'Overview'], ['areas', 'Areas and crowd'], ['incidents', 'Incidents', o.incidents.open, o.incidents.CRITICAL ? 'CRITICAL' : 'NORMAL'],
      ['units', 'Units and scouts', o.units.UNREACHABLE || null, 'CRITICAL'], ['lost', 'Lost persons', o.lost || null, 'VIOLET'],
      ['emergency', 'SOS and evacuation', o.evacuation || proposals().length ? '!' : o.signs || null, o.evacuation || proposals().length ? 'CRITICAL' : 'MODERATE'],
      ['alerts', 'Alerts', fresh || null, 'MODERATE']];
    if (can('OFFICER')) nav.push(['reports', 'Reports']);
    nav.push(['replay', 'Replay']);
    if (o.sites) nav.push(['sites', 'Sites']);
    if (can('ADMIN')) nav.push(['editor', 'Venue editor']);
    nav.push(['settings', 'Venue settings']);
    var online = o.units.online, total = o.units.total;
    cwPut($('nav'), nav.map(function (n) {
      return '<button class="nav-btn' + (S.view === n[0] ? ' on' : '') + '" data-act="go" data-arg="' + n[0] + '">' + icon(I[n[0]], 18, 2) + '<span class="l">' + n[1] + '</span>'
        + (n[2] ? '<span class="nav-badge" style="background:' + cssVar(n[3]) + '">' + esc(n[2]) + '</span>' : '') + '</button>';
    }).join('') + '<div class="sys"><span class="sys-title">System</span>'
      + '<div class="sys-row"><span class="sdot" style="background:' + cssVar(S.state === 'LIVE' ? 'LOW' : 'CRITICAL') + '"></span>' + (S.state === 'LIVE' ? 'Server online' : S.state === 'OFFLINE' ? 'Server not answering' : 'Server answers only in part') + '</div>'
      + '<div class="sys-row"><span class="sdot" style="background:' + cssVar(online === total ? 'LOW' : online === 0 ? 'CRITICAL' : 'MODERATE') + '"></span>' + (o.standIn && !LOOK.good('units') ? 'Devices: not known' : online + ' of ' + total + ' devices online') + '</div>'
      + '<div class="sys-row"><span class="sdot" style="background:' + cssVar(o.automation ? 'LOW' : 'GRAY') + '"></span>Automatic dispatch ' + (o.automation == null ? 'not known' : o.automation ? 'ON' : 'OFF') + '</div>'
      + '<div class="sys-row"><span class="sdot" style="background:' + cssVar('NORMAL') + '"></span>' + fmt(o.archived) + ' archived incidents</div></div>');
  }
  // SOS where nobody has arrived yet. They sound again and again until one has been opened here, or somebody is there
  function openCalls() { return S.incidents.filter(function (i) { return i.call; }); }
  function callMark(i) { return i.id + ' ' + i.reported; }
  function callSeen(id) {
    var marks = openCalls().filter(function (i) { return i.id === id; }).map(callMark);
    store.set('callsSeen', JSON.stringify(seenCalls().concat(marks).slice(-40)));
  }
  function seenCalls() { try { return JSON.parse(store.get('callsSeen')) || []; } catch (e) { return []; } }
  var rangAt = 0;
  function ringAgain() {
    var seen = seenCalls(), now = performance.now();
    if (!openCalls().some(function (i) { return seen.indexOf(callMark(i)) < 0 && S.ownCalls.indexOf(i.id) < 0; })) { rangAt = now; return; }
    if (now - rangAt < 15000) return;
    rangAt = now;
    ring(true);
  }
  function proposals() { return (S.ov && S.ov.proposals) || []; }
  // alarms, and doors and corridors that were marked: {area, to, why, danger, by, since}
  function dangers() { return (S.ov && S.ov.dangers) || []; }
  function dangerName(d) { return d.area + (d.to ? ' - ' + d.to : '') + ' (' + d.why + ')'; }
  // the zone goes with the click: another alarm may come in while the officer reads
  function proposalButtons(p, big) {
    return '<button' + (big ? ' class="btn-sos"' : '') + ' data-act="propstart" data-arg="' + esc(p.zone) + '">' + (S.ov.evacuation ? 'Extend the evacuation' : 'Start evacuation') + '</button>'
      + '<button' + (big ? ' class="btn"' : '') + ' data-act="propdismiss" data-arg="' + esc(p.zone) + '">Dismiss</button>';
  }
  function shortStatus(s) { s = String(s || ''); var i = s.indexOf('checked in'); return i >= 0 ? s.substring(i) : s; }

  // ---------- render ----------
  var TITLES = { reports: 'Reports', replay: 'Replay', sites: 'Sites', editor: 'Venue editor', overview: 'Overview', areas: 'Areas and crowd', incidents: 'Incidents', units: 'Units and scouts', lost: 'Lost persons', emergency: 'SOS and evacuation', alerts: 'Alerts', settings: 'Venue settings' };
  function render() { cwDraw(draw); }
  function draw() {
    compose();
    renderChrome();
    if (!S.ov) return;
    if (S.view === 'editor' && S.ed && S.ed.dragging) return;   // do not redraw under a dragged area
    var body = S.venue.standIn && (S.view === 'settings' || S.view === 'editor') ? none('file') : ({ overview: vOverview, areas: vAreas, incidents: vIncidents, units: vUnits, lost: vLost, emergency: vEmergency, alerts: vAlerts, settings: vSettings,
      reports: vReports, replay: vReplay, sites: vSites, editor: vEditor }[S.view] || vOverview)();
    cwPut($('main'), '<div class="page-head"><div><div class="crumb">CrowdWatch / ' + esc(S.ov.venue) + ' / ' + TITLES[S.view] + '</div><h1>' + TITLES[S.view] + '</h1></div>'
      + '<div class="actions"><button class="btn" data-act="report">' + icon(I.plus, 16) + 'Report incident</button>'
      + '<button class="btn" data-act="go" data-arg="emergency">' + icon(I.emergency, 16) + 'Evacuate</button>'
      + '<button class="btn-sos" data-act="sos">' + icon(I.incidents, 16, 2.4) + 'SOS</button></div></div>' + statusChips() + body, S.view);
    renderBlade();
  }
  function statusChips() {
    var o = S.ov, c = [];
    if (o.automation != null) c.push(o.automation ? ['LOW', 'Automatic dispatch ON' + (o.autoRule ? ' - ' + o.autoRule : ''), 'settings', false] : ['GRAY', 'Automatic dispatch OFF', 'settings', false]);
    proposals().forEach(function (p) { c.push(['CRITICAL', 'Evacuation proposed for ' + p.zone + ' - decide now', 'emergency', true]); });
    S.incidents.forEach(function (i) { if (i.undecided) c.unshift(['CRITICAL', i.unit + ' waits before ' + i.area + ' - decide', 'incident:' + i.id, true]); });
    S.incidents.forEach(function (i) { if (i.nobody) c.unshift(['CRITICAL', 'I' + i.id + ' at ' + i.area + ': nobody is sent - decide', 'incident:' + i.id, true]); });
    if (o.heat && o.heat.band !== 'NONE') c.push([o.heat.band.indexOf('DANGER') >= 0 ? 'CRITICAL' : 'MODERATE', 'Heat index ' + o.heat.index + '\u00B0C - ' + o.heat.band, 'settings', o.heat.band.indexOf('DANGER') >= 0]);
    if (window.cwPlain && can('ADMIN') && !o.drill) c.push(['MODERATE', 'Not encrypted: use HTTPS', 'settings', false]);
    if (o.units.silent) c.push(['CRITICAL', o.units.silent + ' phone' + (o.units.silent > 1 ? 's' : '') + ' silent - call by radio', 'units', false]);
    if (o.lost) c.push(['VIOLET', o.lost + ' lost person' + (o.lost > 1 ? 's' : '') + ' missing', 'lost', true]);
    if (o.signs) c.push(['MODERATE', o.signs + ' public message' + (o.signs > 1 ? 's' : '') + ' to approve', 'emergency', false]);
    if (o.stale) c.push(['GRAY', o.stale + ' area' + (o.stale > 1 ? 's' : '') + ' with doubtful sensor data', 'areas', false]);
    if (o.countCheck && !o.countCheck.ok) c.push(['CRITICAL', 'Counts do not add up: ' + fmt(Math.abs(o.countCheck.difference)) + (o.countCheck.difference > 0 ? ' counted twice?' : ' missing?') + ' - recount', 'settings', true]);
    (o.events || []).forEach(function (e) { c.push(['VIOLET', 'Scheduled peak: ' + e, 'settings', false]); });
    if (o.review) c.push(['MODERATE', o.review + ' automatic dispatch' + (o.review > 1 ? 'es' : '') + ' awaiting review', 'incidents:REVIEW', false]);
    if (o.incidents.waiting) c.push(['CRITICAL', o.incidents.waiting + ' incident' + (o.incidents.waiting > 1 ? 's' : '') + ' waiting for a unit', 'incidents:WAITING', true]);
    S.incidents.filter(function (i) { return i.reminders > 0 && !i.acknowledged && i.unit; }).slice(0, 2).forEach(function (i) {
      c.push(['CRITICAL', i.unit + ' has not acknowledged I' + i.id, 'units', true]);
    });
    S.areas.filter(function (a) { return a.minutesToCritical > 0 && a.minutesToCritical <= 30; }).sort(function (x, y) { return x.minutesToCritical - y.minutesToCritical; }).slice(0, 2).forEach(function (a) {
      c.push(['VIOLET', a.id + ' rising +' + a.ratePerMinute + '/min - CRITICAL in ~' + a.minutesToCritical + ' min', 'areas', false]);
    });
    return '<div class="chips">' + c.map(function (x) {
      return '<button class="chip k-' + x[0] + '" data-act="go" data-arg="' + x[2] + '"><span class="cd' + (x[3] ? ' blink' : '') + '"></span>' + esc(x[1]) + '</button>';
    }).join('') + '</div>';
  }

  // ---------- overview ----------
  function vOverview() {
    var o = S.ov, hi = o.levels.HIGH + o.levels.CRITICAL;
    var busiest = S.areas.slice().sort(function (x, y) { return pct(y) - pct(x); })[0];
    var kp = [
      ['People on site', fmt(o.people), (o.capacity ? Math.round(o.people * 100 / o.capacity) : 0) + '% of ' + fmt(o.capacity) + ' capacity'
        + (o.countCheck ? ' - gates: ' + fmt(o.countCheck.expected) + (o.countCheck.ok ? ' (agrees)' : ' (DIFFERS)') : ''), delta(S.hist.people, '%'), 'NORMAL', I.people, S.hist.people, 'areas'],
      ['Areas HIGH or CRITICAL', hi, hi && busiest ? busiest.id + ' at ' + pct(busiest) + '%' : 'all areas below HIGH', delta(S.hist.high), hi ? 'HIGH' : 'LOW', I.areas, S.hist.high, 'areas'],
      ['Open incidents', o.incidents.open, o.incidents.CRITICAL + ' critical, ' + o.incidents.waiting + ' waiting', delta(S.hist.open), o.incidents.CRITICAL ? 'CRITICAL' : 'NORMAL', I.incidents, S.hist.open, 'incidents'],
      ['Units available', o.units.AVAILABLE, 'of ' + (o.units.total - o.units.OFF_DUTY) + ' on duty', delta(S.hist.avail), o.units.AVAILABLE ? 'LOW' : 'CRITICAL', I.check, S.hist.avail, 'units'],
      ['Awaiting review', o.review, 'automatic dispatches', delta(S.hist.review), 'VIOLET', I.review, S.hist.review, 'incidents:REVIEW']
    ];
    if (o.standIn) ['areas', 'areas', 'incidents', 'units', 'incidents'].forEach(function (part, k) { if (!LOOK.good(part)) { kp[k][1] = '-'; kp[k][2] = 'not known'; } });
    var kpis = '<div class="kpis">' + kp.map(function (k) {
      return '<button class="kpi" style="border-top-color:' + cssVar(k[4]) + '" data-act="go" data-arg="' + k[7] + '"><div class="kpi-top"><span class="kpi-icon k-' + k[4] + '" style="color:' + cssVar(k[4]) + '">' + icon(k[5]) + '</span>'
        + '<span class="kpi-delta k-' + k[4] + '">' + esc(k[3]) + '</span></div><span class="kpi-label">' + k[0] + '</span><span class="kpi-value">' + k[1] + '</span>'
        + '<svg class="spark" viewBox="0 0 120 34" preserveAspectRatio="none"><polyline points="' + spark(k[6]) + '" fill="none" stroke="' + cssVar(k[4]) + '" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round"/></svg>'
        + '<span class="kpi-note">' + esc(k[2]) + '</span></button>';
    }).join('') + '</div>';
    var alerts = S.alerts.slice(0, 6).map(alertRow).join('') || none('alerts', 'No alerts yet.');
    // an SOS is seen here also while the alerts do not come
    if (S.missing.indexOf('alerts') >= 0) alerts = S.incidents.filter(function (i) { return i.priority === 'CRITICAL'; }).map(function (i) {
      return '<button class="task" data-act="inc" data-arg="' + i.id + '" style="cursor:pointer;text-align:left;color:inherit"><span>' + pill('CRITICAL', i.priority) + ' <b>I' + i.id + '</b> ' + esc(i.label) + ' at ' + esc(i.area) + '</span><span class="sub">' + esc(i.reported) + ' - ' + esc(i.device) + '</span></button>';
    }).join('') + alerts;
    return kpis
      + '<div class="row">' + planCard('Live floor plan', hasMap() && S.planMode === 'map' ? 'The venue drawing: colour is the crowd level, blue dots are units, dashed green outlines are exits' : 'Each row is a sector in walking order - colour is the crowd level, a pulsing outline means act now')
      + '<section class="card narrow"><div class="card-head"><h2>Live alerts</h2><button class="link" data-act="go" data-arg="alerts">View all</button></div><div>' + alerts + '</div></section></div>'
      + '<div class="row"><section class="card wide">' + chart() + '</section><section class="card narrow">' + donuts() + '</section></div>';
  }
  function legend() { return '<div class="legend">' + LEVELS.map(function (l) { return '<span><span class="sw" style="background:' + cssVar(l) + '"></span>' + l + '</span>'; }).join('') + '</div>'; }
  function lanes() {
    var bySector = {}, order = [];
    S.areas.forEach(function (a) { if (!bySector[a.sector]) { bySector[a.sector] = []; order.push(a.sector); } bySector[a.sector].push(a); });
    return order.map(function (sec) {
      var list = walkOrder(bySector[sec]);
      return '<div class="lane"><span class="lane-name">' + esc(sec) + '</span><div class="lane-tiles">' + list.map(function (a, k) {
        return tile(a) + (k < list.length - 1 ? '<span class="arrow">' + icon(I.chev, 16, 2.4) + '</span>' : '');
      }).join('') + '</div></div>';
    }).join('');
  }
  // order a sector's areas along their walking links: start at an end of the chain, then follow neighbours
  function walkOrder(list) {
    var ids = {}, out = [], done = {};
    list.forEach(function (a) { ids[a.id] = a; });
    var deg = function (a) { return a.links.filter(function (l) { return ids[l]; }).length; };
    var rest = list.slice().sort(function (x, y) { return deg(x) - deg(y) || (x.id < y.id ? -1 : 1); });
    while (out.length < list.length) {
      var cur = rest.filter(function (a) { return !done[a.id]; })[0];
      while (cur) {
        done[cur.id] = true; out.push(cur);
        var next = cur.links.filter(function (l) { return ids[l] && !done[l]; }).map(function (l) { return ids[l]; })
          .sort(function (x, y) { return deg(x) - deg(y) || (x.id < y.id ? -1 : 1); })[0];
        cur = next;
      }
    }
    return out;
  }
  function tile(a) {
    var p = pct(a), rising = a.minutesToCritical > 0 && a.minutesToCritical <= 30;
    var cls = a.level === 'HIGH' || a.level === 'CRITICAL' ? ' pulse-red' : rising ? ' pulse-amber' : '';
    var doubt = a.stale ? 'STALE' : a.suspect ? 'CHECK' : '';
    var tip = a.name + (a.danger ? ' - nobody is led through: ' + a.danger : '') + (a.stale ? ' - no sensor data: the count may be out of date' : '') + (a.suspect ? ' - sensor count doubtful: ' + a.suspect : '') + (a.flowHeld ? ' - flow held by units next to it' : '') + (a.eventOffset ? ' - scheduled peak: levels start ' + a.eventOffset + ' points earlier' : '');
    return '<button class="tile k-' + (doubt ? 'GRAY' : a.level) + (rising ? ' rising' : '') + (a.evacuating ? ' evac' : '') + (a.danger ? ' danger' : '') + (doubt ? ' doubt' : '') + cls + '" data-act="area" data-arg="' + esc(a.id) + '" title="' + esc(tip) + '">'
      + '<span class="tile-top"><span>' + esc(a.id) + '</span><span class="lv">' + (a.keepOut ? 'NOT SAFE' : a.danger ? 'BLOCKED' : a.evacuating ? 'EVAC' : doubt || a.level) + '</span></span>'
      + '<span class="tile-pct">' + p + '%</span><span class="track"><span class="bar" style="width:' + Math.min(100, p) + '%;background:linear-gradient(90deg,' + cssVar(a.level) + 'AA,' + cssVar(a.level) + ')"></span></span>'
      + '<span class="tile-n">' + fmt(a.occupancy) + ' / ' + fmt(a.capacity) + (a.flowHeld ? ' - HOLD' : '') + '</span>'
      + (a.unitsWanted ? '<span class="tile-units' + (a.unitsHere < a.unitsWanted ? ' short' : '') + '">' + a.unitsHere + ' of ' + a.unitsWanted + ' units</span>' : '') + '</button>';
  }
  // a unit's message: only who it is from, and about what, is the server's; the rest is what somebody typed
  function fromUnit(text) {
    var m = /^(\S+(?: about I\d+)?:) ([\s\S]*?)( \[photo\])?$/.exec(text);
    return m ? '<span class="srv">' + esc(m[1]) + '</span> ' + said(m[2]) + (m[3] ? ' <span class="srv">[photo]</span>' : '') : esc(text);
  }
  function alertRow(a) {
    var k = AKIND[a.kind] || ['GRAY', I.alerts];
    return '<div class="al"><span class="al-icon k-' + k[0] + '">' + icon(k[1], 14, 2.4) + '</span><div class="al-body"><span class="al-meta">' + pill(k[0], a.kind.replace('_', ' ')) + '<span class="sub">' + alertTime(a) + (a.ref ? ' - ' + esc(a.ref) : '') + '</span></span>'
      + (a.kind === 'MESSAGE' ? '<span class="al-text" dir="auto">' + fromUnit(a.text) : '<span class="al-text srv" dir="auto">' + esc(a.text)) + '</span>'
      + (a.kind === 'VISITOR' ? '<div class="actions"><button class="btn sm" data-act="visitorinc" data-arg="' + esc(JSON.stringify([a.ref, a.text])) + '">Report it as an incident</button></div>' : '') + '</div></div>';
  }
  function chart() {
    var t = S.venue ? S.venue.thresholds : [50, 80, 95], now = Date.now(), oldest = now;
    S.top.forEach(function (id) { var s = S.series[id]; if (s && s.length && s[0].t < oldest) oldest = s[0].t; });
    // the window grows with the data held: 5 minutes after a fresh start, up to 60
    var win = Math.max(5, Math.min(CHART_MIN, Math.ceil((now - oldest) / 300000) * 5)), from = now - win * 60000;
    var cols = ['HIGH', 'VIOLET', 'NORMAL'];
    var y = function (p) { return Math.round(220 - Math.max(0, Math.min(105, p)) * 2.1); };
    var x = function (tm) { return Math.round((tm - from) * 600 / (win * 60000)); };
    var lines = S.top.map(function (id, k) {
      var s = (S.series[id] || []).filter(function (pt) { return pt.t >= from; });
      if (!s.length) return '';
      var pts = s.map(function (pt) { return x(pt.t) + ',' + y(pt.p); });
      if (s.length === 1) pts.unshift('0,' + y(s[0].p));
      var col = cssVar(cols[k]);
      return '<polygon points="' + pts[0].split(',')[0] + ',220 ' + pts.join(' ') + ' ' + pts[pts.length - 1].split(',')[0] + ',220" fill="url(#cwFill' + k + ')"/>'
        + '<polyline points="' + pts.join(' ') + '" fill="none" stroke="' + col + '" stroke-width="3" stroke-linecap="round" stroke-linejoin="round"/>'
        + '<circle cx="' + pts[pts.length - 1].split(',')[0] + '" cy="' + pts[pts.length - 1].split(',')[1] + '" r="4.5" fill="' + col + '"/>';
    }).join('');
    var defs = cols.map(function (c, k) { return '<linearGradient id="cwFill' + k + '" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="' + cssVar(c) + '" stop-opacity="0.30"/><stop offset="1" stop-color="' + cssVar(c) + '" stop-opacity="0"/></linearGradient>'; }).join('');
    var grid = [0, 1, 2, 3, 4].map(function (q) { var gx = q * 150; return '<line x1="' + gx + '" y1="0" x2="' + gx + '" y2="220" stroke="' + cssVar('border') + '" stroke-width="1"/>'; }).join('');
    return '<div class="card-head"><div><h2>Occupancy - last ' + win + ' minutes</h2><span class="sub">The three busiest areas. Dashed lines: HIGH ' + t[1] + '% and CRITICAL ' + t[2] + '%</span></div>'
      + '<div class="chart-legend">' + S.top.map(function (id, k) { return '<span><i style="background:' + cssVar(cols[k]) + '"></i>' + esc(id) + '</span>'; }).join('') + '</div></div>'
      + '<svg class="chart" viewBox="0 0 600 230" preserveAspectRatio="none" role="img" aria-label="Occupancy of ' + esc(S.top.join(', ')) + ' over the last hour"><defs>' + defs + '</defs>' + grid
      + '<line x1="0" y1="' + y(t[1]) + '" x2="600" y2="' + y(t[1]) + '" stroke="' + cssVar('MODERATE') + '" stroke-width="1.5" stroke-dasharray="6 6"/>'
      + '<line x1="0" y1="' + y(t[2]) + '" x2="600" y2="' + y(t[2]) + '" stroke="' + cssVar('CRITICAL') + '" stroke-width="1.5" stroke-dasharray="6 6"/>' + lines + '</svg>'
      + '<div class="sub" style="display:flex;justify-content:space-between"><span>-' + win + ' min</span><span>-' + (win * 3 / 4) + '</span><span>-' + (win / 2) + '</span><span>-' + (win / 4) + '</span><span>now</span></div>';
  }
  function donut(parts, total, label) {
    var at = 0, stops = parts.filter(function (p) { return p[1] > 0; }).map(function (p) { var s = at; at += p[1] / Math.max(1, total) * 360; return cssVar(p[2]) + ' ' + s + 'deg ' + at + 'deg'; });
    if (!stops.length) stops = [cssVar('border') + ' 0deg 360deg'];
    return '<div class="donut-wrap"><div class="donut" style="background:conic-gradient(' + stops.join(',') + ')"><div class="donut-hole"><b>' + total + '</b><span class="sub">' + label + '</span></div></div>'
      + '<div class="donut-legend">' + parts.map(function (p) { return '<span><span class="ld" style="background:' + cssVar(p[2]) + '"></span>' + p[0] + ' <b>' + p[1] + '</b></span>'; }).join('') + '</div></div>';
  }
  function unitDonut(u) {
    return donut([['Available', u.AVAILABLE, 'LOW'], ['Busy', u.BUSY, 'NORMAL'], ['Unreachable', u.UNREACHABLE, 'CRITICAL'], ['Off duty', u.OFF_DUTY, 'GRAY']]
      .concat(u.calledForHelp ? [['Called for help', u.calledForHelp, 'CRITICAL']] : []), u.total, 'units');
  }
  function donuts() {
    var i = S.ov.incidents;
    return '<h2>Units</h2>' + unitDonut(S.ov.units)
      + '<h2>Open incidents</h2>' + donut([['Critical', i.CRITICAL, 'CRITICAL'], ['High', i.HIGH, 'HIGH'], ['Normal', i.NORMAL, 'NORMAL'], ['Low', i.LOW, 'MODERATE']], i.open, 'open');
  }

  // ---------- areas ----------
  function vAreas() {
    var rows = S.areas.slice().sort(function (x, y) { return pct(y) - pct(x); }).map(function (a) {
      var p = pct(a), trend = a.ratePerMinute ? (a.ratePerMinute > 0 ? '+' : '') + a.ratePerMinute + '/min' + (a.minutesToCritical > 0 ? ', CRITICAL in ~' + a.minutesToCritical + ' min' : '') : 'steady';
      return '<tr class="click" data-act="area" data-arg="' + esc(a.id) + '"><td><b>' + esc(a.id) + '</b><div class="sub">' + esc(a.name) + '</div></td><td>' + esc(a.sector) + '</td>'
        + '<td><span class="mini"><span class="bar" style="width:' + Math.min(100, p) + '%;background:' + cssVar(a.level) + '"></span></span>' + p + '%</td>'
        + '<td>' + fmt(a.occupancy) + ' / ' + fmt(a.capacity) + (a.size ? '<div class="sub">' + a.density.toFixed(1) + ' per m&sup2; (' + fmt(a.size) + ' m&sup2;)</div>' : '') + '</td><td>' + pill(a.level, a.level) + (a.evacuating ? ' ' + pill('HIGH', 'EVACUATING') : '') + (a.restricted ? ' ' + pill('GRAY', 'staff only') : '') + '</td>'
        + '<td style="color:' + (a.minutesToCritical > 0 ? cssVar('VIOLET-t') : a.ratePerMinute > 0 ? cssVar('MODERATE-t') : cssVar('sub')) + ';font-weight:' + (a.ratePerMinute ? 700 : 400) + '">' + esc(trend) + '</td>'
        + '<td>' + (a.unitsWanted ? '<b style="color:' + (a.unitsHere < a.unitsWanted ? cssVar('CRITICAL-t') : cssVar('LOW-t')) + '">' + a.unitsHere + ' of ' + a.unitsWanted + '</b>' : a.unitsHere) + '</td>'
        + '<td class="sub">' + esc(a.links.join(', ')) + '</td></tr>';
    }).join('');
    return planCard('Live floor plan', 'Click an area to enter a head count')
      + '<section class="card"><div class="card-head"><h2>All areas by load</h2><span class="sub">' + S.areas.length + ' areas</span></div><div class="tbl-wrap"><table><thead><tr><th>Area</th><th>Sector</th><th>Load</th><th>People</th><th>Level</th><th>Trend</th><th>Units</th><th>Leads to</th></tr></thead><tbody>' + rows + '</tbody></table></div></section>';
  }
  function areaDialog(id) {
    var a = S.areas.filter(function (x) { return x.id === id; })[0];
    if (!a) return;
    modal('blue', a.id + ' - ' + a.name, a.sector + ' - ' + pct(a) + '% (' + a.level + '), ' + fmt(a.occupancy) + ' of ' + fmt(a.capacity),
      '<form class="form" data-form="count" data-arg="' + esc(a.id) + '"><label>People counted now<input id="fCount" type="number" min="0" required value="' + a.occupancy + '"></label>'
      + '<div class="inline"><button type="button" class="btn" data-act="adj" data-many data-arg="-10">-10</button><button type="button" class="btn" data-act="adj" data-many data-arg="-1">-1</button><button type="button" class="btn" data-act="adj" data-many data-arg="1">+1</button><button type="button" class="btn" data-act="adj" data-many data-arg="10">+10</button></div>'
      + '<div class="sub">Trend: ' + (a.ratePerMinute ? a.ratePerMinute + ' people a minute' : 'steady') + '. Leads to: ' + esc(a.links.join(', ') || 'nothing') + '.</div>'
      + (a.size ? '<div class="sub">Density: <b>' + a.density.toFixed(1) + ' people per m&sup2;</b> on ' + fmt(a.size) + ' m&sup2; (' + esc(a.densityLevel) + '). About 4 per m&sup2; is dangerous, 5 and more risks crushing.</div>' : '')
      + (a.camera ? '<div><a class="btn" href="' + esc(a.camera) + '" target="_blank" rel="noopener noreferrer">Open the camera view</a></div>' : '')
      + '<div class="dialog-foot"><button type="button" class="btn" data-act="close">Cancel</button><button class="btn-primary">Save count</button></div></form>');
    $('fCount').focus();
  }

  // ---------- incidents ----------
  function vIncidents() {
    var f = S.incFilter, list = S.incidents.filter(function (i) {
      return f === 'OPEN' || (f === 'REVIEW' ? i.review : f === 'WAITING' ? i.status === 'WAITING' : f === 'AUTO' ? i.automatic : i.priority === f);
    });
    var count = function (k) { return S.incidents.filter(function (i) { return k === 'OPEN' || (k === 'REVIEW' ? i.review : k === 'WAITING' ? i.status === 'WAITING' : k === 'AUTO' ? i.automatic : i.priority === k); }).length; };
    var chips = [['OPEN', 'All open', 'NORMAL'], ['CRITICAL', 'Critical', 'CRITICAL'], ['WAITING', 'Waiting for a unit', 'MODERATE'], ['REVIEW', 'Awaiting review', 'VIOLET'], ['AUTO', 'Automatic', 'NORMAL']];
    var rows = list.map(function (i) {
      return '<tr class="click' + (S.sel === i.id ? ' sel' : '') + '" data-act="inc" data-arg="' + i.id + '"><td><b>I' + i.id + '</b></td><td>' + esc(i.label) + (i.automatic ? ' ' + pill('VIOLET', i.review ? 'AUTO - review' : 'AUTO') : '') + '</td>'
        + '<td>' + pill(PRI[i.priority], i.priority) + '</td><td>' + esc(i.area) + '</td><td>' + pill(STATUS[i.status] || 'GRAY', i.status.replace('_', ' ')) + '</td>'
        + '<td>' + (i.unit ? esc(i.unit) : '<span class="sub">-</span>') + '<div class="sub" style="color:' + ((i.reminders || /silent|nobody/.test(i.device)) && !i.acknowledged ? cssVar('CRITICAL-t') : '') + '">' + esc(i.device) + '</div></td>'
        + '<td>' + i.minutesOpen + ' min<div class="sub">' + esc(i.reported) + '</div></td></tr>';
    }).join('');
    return '<div class="chips">' + chips.map(function (c) { return '<button class="chip k-' + c[2] + (f === c[0] ? ' sel' : '') + '" data-act="incf" data-arg="' + c[0] + '">' + c[1] + ' <b>' + count(c[0]) + '</b></button>'; }).join('') + '</div>'
      + '<section class="card"><div class="card-head"><div><h2>Open incidents</h2><span class="sub">Most urgent first. Click one for details, route and actions.</span></div></div>'
      + (rows ? '<div class="tbl-wrap"><table><thead><tr><th>ID</th><th>What</th><th>Priority</th><th>Area</th><th>Status</th><th>Unit and device</th><th>Open</th></tr></thead><tbody>' + rows + '</tbody></table></div>' : none('incidents', 'Nothing here. ' + (f === 'OPEN' ? 'No open incidents.' : ''))) + '</section>';
  }
  function renderBlade() {
    var bl = $('blade'), d = S.detail;
    if (S.sel == null || !d) {
      var inside = bl.contains(document.activeElement), back = S.sel == null && bl.back && document.querySelector(bl.back);
      bl.hidden = true;
      if (S.sel == null) bl.back = bl.cwOf = null;
      if (inside && back) back.focus({ preventScroll: true });
      return;
    }
    var opened = bl.cwOf !== S.sel;
    bl.hidden = false;
    if (!d.ok) { cwPut(bl, '<div class="blade-head" style="background:linear-gradient(135deg,#2F7CF6,#8B5CF6)"><button class="x" data-act="unsel" aria-label="Close">x</button><h2>I' + S.sel + '</h2></div><div class="blade-body"><div class="empty">' + esc(d.message) + '</div></div>', S.sel); return; }
    var k = PRI[d.priority], c1 = cssVar(k);
    var units = d.free || [];   // nearest first, by ways around a danger
    var acts = '';
    if (d.open) {
      if (d.automatic && !d.reviewedBy) acts += '<button class="btn-green" data-act="review" data-arg="true">' + icon(I.check, 16) + ' Approve dispatch</button><button class="btn" data-act="review" data-arg="false">Reject</button>';
      if (d.status === 'ASSIGNED') acts += '<button class="btn" data-act="onscene">Confirm on scene</button>';
      acts += '<button class="btn" data-act="escalate">Escalate</button>';
      if (d.lost && !d.foundWhere) acts += '<button class="btn-green" data-act="foundopen" data-arg="' + d.id + '">Person found...</button>';
    }
    cwPut(bl, '<div class="blade-head" style="background:linear-gradient(135deg,' + c1 + ',' + c1 + '99)"><button class="x" data-act="unsel" aria-label="Close">x</button>'
      + '<span style="font-size:12px;font-weight:700;opacity:.9">I' + d.id + ' - ' + esc(d.priority) + (d.automatic ? ' - AUTOMATIC' : '') + '</span><h2>' + esc(d.label) + ' at ' + esc(d.area) + '</h2>'
      + '<span style="font-size:13px">' + esc(d.status.replace('_', ' ')) + (d.unit ? ' - ' + esc(d.unit) + ': ' + esc(d.device) : ' - ' + esc(d.device)) + '</span></div>'
      // first what somebody has to decide, then everything about it
      + '<div class="blade-body">'
      + (d.stopped ? '<div class="decide"><b>' + esc(d.unit) + ' waits before ' + esc(d.area) + '</b><span class="srv">' + esc(d.stopped) + '</span><span>Somebody may be in danger there. Ask the unit what it sees, and the emergency services; then decide.</span>'
        + '<div class="blade-actions"><button class="btn-sos" data-act="goin" data-arg="' + d.id + '">Send ' + esc(d.unit) + ' in</button><button class="btn" data-act="callback" data-arg="' + d.id + '">Call ' + esc(d.unit) + ' back</button></div></div>' : '')
      + (d.nobody ? '<div class="decide"><b>NOBODY IS SENT to ' + esc(d.area) + '</b><span class="srv">' + esc(d.nobody) + '</span></div>' : '')
      + (d.askCaller ? '<form class="form" data-form="caller"><div class="inline"><label>Did one of your units call for help itself?<select id="bCaller" data-keep required>' + callers('Choose a unit') + '</select></label></div>'
        + '<button class="btn">It needs help itself</button></form>' : '')
      + '<dl class="kv"><dt>Area</dt><dd>' + esc(d.area) + ' - ' + esc(d.areaName) + '</dd><dt>Reported</dt><dd>' + esc(d.reported) + '</dd>'
      + '<dt>Details</dt><dd>' + (d.automatic ? '<span class="srv">' + esc(d.details || '-') + '</span>' : said(d.details || '-')) + '</dd>' + (d.contact ? '<dt>Contact</dt><dd>' + said(d.contact) + '</dd>' : '') + (d.language ? '<dt>Language</dt><dd>' + esc(d.language) + '</dd>' : '')
      + (d.lost ? '<dt>Lost person</dt><dd>' + (d.foundWhere ? '<b>FOUND at ' + esc(d.foundWhere) + '</b> by ' + esc(d.foundBy) : '<b>MISSING</b> - search ' + esc(d.search.join(', '))) + '</dd><dt>Meeting point</dt><dd>' + esc(d.meeting) + '</dd>' : '')
      + (d.caller ? '<dt>Needs help</dt><dd>' + esc(d.caller) + '</dd>' : '')
      + '<dt>Unit</dt><dd>' + esc(d.unit || 'none yet') + '</dd><dt>Route</dt><dd>' + esc(d.route) + '</dd>' + (d.automatic ? '<dt>Review</dt><dd>' + esc(d.reviewedBy ? 'reviewed by ' + d.reviewedBy : 'awaiting an officer') + '</dd>' : '') + '</dl>'
      + (acts ? '<div class="blade-actions">' + acts + '</div>' : '')
      + (d.open ? '<form class="form" data-form="reassign"><div class="inline"><label>Send another unit<select id="bUnit" data-keep required>' + (units.length ? '<option value="">Choose a unit</option>' + units.map(function (u) { return '<option value="' + esc(u.id) + '">' + esc(u.id + ' - ' + u.name + ' (' + u.area + ', ' + (u.min < 0 ? 'no way there' : u.min + ' min') + ')') + '</option>'; }).join('') : '<option value="">no unit available</option>') + '</select></label>'
        + '<label>Reason<input id="bReason" data-keep placeholder="optional"></label></div><button class="btn"' + (units.length ? '' : ' disabled') + '>Reassign</button></form>'
        + '<form class="form" data-form="resolve"><label>Resolve with a note<textarea id="bNote" data-keep required maxlength="300" placeholder="What was done"></textarea></label><button class="btn-primary">' + icon(I.check, 16) + ' Resolve incident</button></form>' : '')
      + messagesBlock(S.msgs['i' + d.id] || [], d.unit ? '<form class="form" data-form="imsg"><label>Message to ' + esc(d.unit) + '<input id="bMsg" data-keep maxlength="300" placeholder="e.g. Bring the child to ARRIVALS-1"></label><button class="btn">Send</button></form>' : '')
      + '<h2>Timeline</h2><div class="timeline">' + d.history.map(function (h) { return '<div class="tl"><div class="t">' + esc(h.t) + '</div><span class="srv" dir="auto">' + esc(h.text) + '</span></div>'; }).join('') + '</div></div>', S.sel);
    if (opened) bl.querySelector('.x').focus({ preventScroll: true });   // the keyboard goes with it, and back to the row when it closes
    placeBlade();
  }
  // an incident is open most of the time in a control room: it begins below "Report incident", "Evacuate" and "SOS"
  function placeBlade() {
    var head = document.querySelector('.page-head');
    if (head && !$('blade').hidden) $('blade').style.top = Math.max(0, Math.round(head.getBoundingClientRect().bottom)) + 'px';
  }
  addEventListener('scroll', placeBlade, { passive: true });
  addEventListener('resize', placeBlade);
  function select(id) {
    if (S.sel == null) $('blade').back = cwControl(document.activeElement);
    callSeen(id);
    S.sel = id; S.detail = null;
    api('/api/incident?id=' + id).then(function (d) { S.detail = d; render(); }).catch(fail);
  }

  // ---------- units ----------
  function vUnits() {
    var o = S.ov;
    var cards = S.units.map(function (u) {
      var k = u.call ? 'CRITICAL' : USTAT[u.status] || 'GRAY';
      return '<section class="card unit"><div class="unit-head"><span class="u-av" style="background:linear-gradient(135deg,' + cssVar(k === 'GRAY' ? 'sub' : k) + ',' + cssVar(k === 'GRAY' ? 'sub' : k) + 'AA)">' + esc(u.id) + '</span>'
        + '<span class="u-name"><b>' + esc(u.name) + '</b><span class="sub">' + esc(u.area) + ' - ' + esc(u.sector) + '</span></span>' + pill(k, u.call ? 'CALLED FOR HELP' : u.status.replace('_', ' ')) + '</div>'
        + '<div class="sub" style="display:flex;align-items:center;gap:6px"><span class="sdot" style="background:' + cssVar(u.online ? 'LOW' : u.silent ? 'CRITICAL' : 'GRAY') + '"></span>'
        + (u.silent ? '<b style="color:' + cssVar('CRITICAL-t') + '">' + (u.silentMinutes < 0 ? 'No phone connected - call by radio' : 'Phone silent for ' + u.silentMinutes + ' min - call by radio') + '</b>'
          : 'Device ' + (u.online ? 'online' : 'offline') + (u.lastContact ? ' - last contact ' + esc(u.lastContact) : ' - never connected')) + '</div>'
        + (u.skills ? '<div class="sub">Skills: ' + esc(u.skills) + '</div>' : '')
        + (u.battery >= 0 ? '<div class="sub" style="' + (u.battery <= 15 ? 'color:' + cssVar('CRITICAL-t') + ';font-weight:700' : '') + '">Phone battery ' + u.battery + '%</div>' : '')
        + '<div><button class="btn sm" data-act="umsg" data-arg="' + esc(u.id) + '">Messages</button></div>'
        + (u.reinforcing ? '<div>' + pill('HIGH', 'REINFORCING ' + u.reinforcing) + (u.home ? ' <span class="sub">returns to ' + esc(u.home) + '</span>' : '') + '</div>' : '')
        + (u.call ? '<button class="task" data-act="inc" data-arg="' + u.call + '" style="cursor:pointer;text-align:left;color:inherit"><span><b>I' + u.call + '</b> SOS</span>'
          + '<span class="sub" style="color:' + cssVar('CRITICAL-t') + '">Called for help: gets no other task until this is closed</span></button>' : '')
        + (u.task ? '<button class="task" data-act="inc" data-arg="' + u.task.id + '" style="cursor:pointer;text-align:left;color:inherit"><span>' + pill(PRI[u.task.priority], u.task.priority) + ' <b>I' + u.task.id + '</b> ' + esc(u.task.label) + ' at ' + esc(u.task.area) + '</span>'
          + '<span class="sub" style="color:' + (/reminder|silent|decide/.test(u.task.device) ? cssVar('CRITICAL-t') : '') + '">' + esc(u.task.device) + '</span></button>' : u.call ? '' : '<div class="task"><span class="sub">No task - ready to be sent</span></div>')
        + '</section>';
    }).join('');
    return '<div class="row"><section class="card narrow">' + unitDonut(o.units) + '</section>'
      + '<section class="card wide"><h2>Scout devices</h2><div class="sub">Scouts open <b>/scout</b> on their issued phone with the scout key. Tasks arrive there and on the radio gateway; a task that is not acknowledged within the set minutes is sent again and then raised as an alert.</div>'
      + '<div style="display:flex;gap:18px;flex-wrap:wrap"><div><div class="kpi-value">' + o.units.online + '<span class="sub"> / ' + o.units.total + '</span></div><div class="sub">devices online</div></div>'
      + '<div><div class="kpi-value">' + o.incidents.unacknowledged + '</div><div class="sub">tasks not yet acknowledged</div></div></div></section></div>'
      + '<div class="units">' + cards + '</div>';
  }

  // ---------- emergency ----------
  function zoneOptions(sel) {
    var v = S.venue;
    return '<option value="">Choose an area or sector</option><optgroup label="Sectors">' + v.sectors.map(function (s) { return '<option' + (s === sel ? ' selected' : '') + '>' + esc(s) + '</option>'; }).join('') + '</optgroup>'
      + ((v.fireZones || []).length ? '<optgroup label="Fire zones">' + v.fireZones.map(function (s) { return '<option' + (s === sel ? ' selected' : '') + '>' + esc(s) + '</option>'; }).join('') + '</optgroup>' : '')
      + '<optgroup label="Areas">' + v.areas.map(function (s) { return '<option' + (s === sel ? ' selected' : '') + '>' + esc(s) + '</option>'; }).join('') + '</optgroup>';
  }

  // ---------- venue map ----------
  function hasMap() { return S.layout && S.layout.map; }
  function planCard(title, sub) {
    var map = hasMap() && S.planMode === 'map';
    return '<section class="card wide"><div class="card-head"><div><h2>' + title + '</h2><span class="sub">' + sub + '</span></div><div class="actions">'
      + (hasMap() ? '<div class="seg"><button class="' + (map ? 'on' : '') + '" data-act="plan" data-arg="map">Map</button><button class="' + (map ? '' : 'on') + '" data-act="plan" data-arg="lanes">Lanes</button></div>' : '')
      + legend() + '</div></div>' + (map ? venueMap(S.ov.evacuation && S.preview && !S.preview.preview ? S.preview.rows : null) : lanes()) + '</section>';
  }
  /**
   * The venue drawing with every area on it in its crowd colour, the number of units there, exits with their
   * flow, and (when rows are given) the evacuation routes as arrows, thicker for more people.
   */
  // the venue's drawing may be dark or light, whatever the page is: light letters with a dark edge can be read on both
  var ONMAP = { LOW: '#86EFAC', MODERATE: '#FFD166', HIGH: '#FDBA74', CRITICAL: '#FFB3BB', GRAY: '#E2E8F0' };
  // the road sign for "no entry"
  function noEntry(x, y, r) {
    return '<g class="no-way"><circle cx="' + x + '" cy="' + y + '" r="' + r + '" fill="#E11D48" stroke="#fff" stroke-width="2"/><rect x="' + (x - r * 0.6) + '" y="' + (y - r * 0.16) + '" width="' + r * 1.2 + '" height="' + r * 0.32 + '" fill="#fff"/></g>';
  }
  function venueMap(rows, frame) {
    var L = S.layout, W = L.w, H = L.h, fs = Math.max(11, Math.round(W / 95));
    var byId = {}; S.areas.forEach(function (a) { byId[a.id] = a; });
    if (frame) Object.keys(frame).forEach(function (id) { if (byId[id]) byId[id] = Object.assign({}, byId[id], { occupancy: frame[id][0], level: frame[id][1], stale: false, suspect: null, evacuating: false }); });
    var centre = {}; L.areas.forEach(function (p) { centre[p.id] = [p.x + p.w / 2, p.y + p.h / 2]; });
    var unitsAt = {}; S.units.forEach(function (u) { if (u.status !== 'OFF_DUTY') unitsAt[u.area] = (unitsAt[u.area] || 0) + 1; });
    var svg = '<svg class="venue-map" viewBox="0 0 ' + W + ' ' + H + '" role="img" aria-label="Venue map with live crowd levels">'
      + '<defs><marker id="cwArrow" viewBox="0 0 10 10" refX="7" refY="5" markerWidth="5" markerHeight="5" orient="auto-start-reverse"><path d="M0,0 L10,5 L0,10 z" fill="' + cssVar('LOW') + '"/></marker>'
      + '<marker id="cwArrowZ" viewBox="0 0 10 10" refX="7" refY="5" markerWidth="5" markerHeight="5" orient="auto-start-reverse"><path d="M0,0 L10,5 L0,10 z" fill="' + cssVar('HIGH') + '"/></marker></defs>'
      + (S.mapUrl ? '<image href="' + S.mapUrl + '" x="0" y="0" width="' + W + '" height="' + H + '" preserveAspectRatio="none"/>' : '<rect width="' + W + '" height="' + H + '" fill="' + cssVar('tint') + '"/>');
    L.areas.forEach(function (p) {
      var a = byId[p.id] || p, lv = a.restricted ? 'GRAY' : (a.stale || a.suspect) ? 'GRAY' : a.level, col = cssVar(lv);
      var hot = !a.restricted && (a.level === 'HIGH' || a.level === 'CRITICAL');
      svg += '<g class="ma' + (hot ? ' hot' : '') + '" data-act="area" data-arg="' + esc(p.id) + '"><title>' + esc((a.name || p.id) + ' - ' + (a.restricted ? 'staff only' : pct(a) + '% ' + a.level) + (a.danger ? ' - ' + a.danger : '')) + '</title>'
        + (p.shape ? '<polygon points="' + p.shape.join(' ') + '"' : '<rect x="' + p.x + '" y="' + p.y + '" width="' + p.w + '" height="' + p.h + '" rx="8"') + ' stroke-linejoin="round" fill="' + col + '" fill-opacity="' + (a.restricted ? 0.12 : hot ? 0.42 : 0.26) + '" stroke="' + col + '" stroke-width="' + (hot ? 4 : 2)
        + '"' + (p.exit ? ' stroke-dasharray="10 6"' : '') + (a.evacuating ? ' stroke-dasharray="4 4"' : '') + '/>'
        + '<text x="' + (p.x + 7) + '" y="' + (p.y + fs + 4) + '" font-size="' + fs + '" font-weight="800" fill="#fff">' + esc(p.id) + '</text>'
        + (a.restricted ? '' : '<text x="' + (p.x + 7) + '" y="' + (p.y + 2 * fs + 8) + '" font-size="' + Math.round(fs * 1.25) + '" font-weight="800" fill="' + ONMAP[lv] + '">' + pct(a) + '%</text>')
        + (a.danger && !frame ? noEntry(p.x + p.w / 2, p.y + p.h / 2, fs * 1.4) : '')
        + (p.exit ? '<text x="' + (p.x + p.w - 7) + '" y="' + (p.y + p.h - 8) + '" text-anchor="end" font-size="' + fs + '" font-weight="800" fill="' + ONMAP.LOW + '">EXIT' + (p.flow ? ' ' + fmt(p.flow) + '/min' : '') + '</text>' : '')
        + (unitsAt[p.id] ? '<g><circle cx="' + (p.x + p.w - fs) + '" cy="' + (p.y + fs) + '" r="' + fs * 0.85 + '" fill="' + cssVar('accent') + '"/><text x="' + (p.x + p.w - fs) + '" y="' + (p.y + fs * 1.35) + '" text-anchor="middle" font-size="' + fs + '" font-weight="800" fill="#fff">' + unitsAt[p.id] + '</text></g>' : '')
        + '</g>';
    });
    if (!frame) dangers().forEach(function (d) {
      var a = centre[d.area], b = d.to && centre[d.to];
      if (!a || !b) return;
      svg += '<g><title>' + esc(dangerName(d)) + '</title>' + noEntry((a[0] + b[0]) / 2, (a[1] + b[1]) / 2, fs) + '</g>';
    });
    if (rows) {
      var drawn = {};
      rows.forEach(function (r) {
        if (r.exit === '-') return;   // there is no way, only words about it
        var ids = String(r.path).replace(/^\[|\]$/g, '').split(' -> ');
        if (ids.length < 2 || drawn[r.path]) return;
        drawn[r.path] = true;
        var pts = ids.map(function (id) { return centre[id]; }).filter(Boolean);
        if (pts.length < 2) return;
        var people = parseInt(r.people, 10) || 0, w = people > 0 ? Math.max(3, Math.min(14, Math.log(people + 1) * 1.4)) : 2;
        svg += '<polyline points="' + pts.map(function (q) { return q[0] + ',' + q[1]; }).join(' ') + '" fill="none" stroke="' + cssVar(r.inZone ? 'HIGH' : 'LOW') + '" stroke-opacity="0.9" stroke-width="' + w
          + '" stroke-linecap="round" stroke-linejoin="round" marker-end="url(#' + (r.inZone ? 'cwArrowZ' : 'cwArrow') + ')"><title>' + esc(r.from + ' -> ' + r.exit + (people ? ': ' + fmt(people) + ' people, out in about ' + r.clear + ' min' : '')) + '</title></polyline>';
      });
    }
    return svg + '</svg>';
  }
  // Without an area nothing is filled in: help would go to the first place of the list if nobody noticed that it was not chosen.
  function areaOptions(id) {
    return (id ? '' : '<option value="">Choose the place</option>') + S.venue.areas.map(function (s) { return '<option' + (s === id ? ' selected' : '') + '>' + esc(s) + '</option>'; }).join('');
  }
  function signsCard() {
    var pend = S.signs.filter(function (a) { return a.status === 'PROPOSED'; }), done = S.signs.filter(function (a) { return a.status !== 'PROPOSED'; }).slice(0, 5);
    return '<div class="card-head"><div><h2>' + icon(I.sign, 18) + ' Public screens and PA</h2><span class="sub">The system drafts messages (busy areas, evacuation, long-missing persons). Nothing reaches the public until an officer approves it.</span></div></div>'
      + (pend.length ? pend.map(function (a) {
        return '<div class="task"><span class="sub">#' + a.id + ' drafted ' + esc(a.time) + ' about ' + esc(a.ref) + '</span><b>' + said(a.text) + '</b><div class="actions">'
          + '<button class="btn-green" data-act="signok" data-arg="' + a.id + '">Approve and send</button><button class="btn sm" data-act="signno" data-arg="' + a.id + '">Reject</button></div></div>';
      }).join('') : '<div class="empty">No drafts waiting.</div>')
      + '<form class="form" data-form="announce"><div class="inline"><label>Your own message<input id="anText" data-keep maxlength="300" placeholder="e.g. Gate C is closed, please use Gate B"></label><button class="btn-primary">Send to screens and PA</button></div></form>'
      + (done.length ? '<div class="sub">Recent: ' + done.map(function (a) { return '#' + a.id + ' ' + a.status.toLowerCase() + (a.by ? ' by ' + esc(a.by) : ''); }).join(' - ') + '</div>' : '');
  }
  // where nobody is led through, and marking such a place
  function blockedCard() {
    var at = $('kArea') ? $('kArea').value : '', near = [];
    ((S.layout && S.layout.links) || []).forEach(function (l) { if (l.a === at) near.push(l.b); else if (l.b === at) near.push(l.a); });
    return '<div class="card-head"><div><h2>' + icon(I.review, 18) + ' Blocked and dangerous places</h2><span class="sub">Evacuation plans, public routes and the ways of your units lead around these places. The place of an alarm is one of them at once, until an officer dismisses the alarm or ends the evacuation.</span></div></div>'
      + (S.ov.evacuation && !dangers().some(function (d) { return d.danger; }) ? '<div class="task"><div>' + pill('CRITICAL', 'NOT KNOWN') + ' <b>Nobody has said where the danger is: the ways out may lead through it.</b></div></div>' : '')
      + (dangers().length ? dangers().map(function (d) {
        return '<div class="task"><div>' + pill(d.danger ? 'CRITICAL' : 'MODERATE', d.danger ? 'NOT SAFE' : 'BLOCKED') + ' <b class="no-i18n">' + esc(dangerName(d)) + '</b></div><span class="sub">' + (d.by ? 'marked by ' + esc(d.by) : 'alarm') + ' at ' + esc(d.since) + '</span>'
          + (d.inside ? '<b class="inside">Told to get out, and still there as far as we know: <span class="no-i18n">' + esc(d.inside) + '</span></b>' : '')
          + (can('OFFICER') ? '<div class="actions"><button class="btn sm" data-act="unblock" data-arg="' + esc(d.area + '|' + d.to) + '">Open it again</button></div>' : '') + '</div>';
      }).join('') : S.ov.evacuation ? '' : none(S.ov.standIn ? 'areas' : 'ov', 'None.'))
      + '<form class="form" data-form="block"><div class="inline"><label>Where<select id="kArea" data-keep required>' + areaOptions('') + '</select></label><label>Only the passage to<select id="kTo" data-keep><option value="">the whole place</option>' + near.sort().map(function (s) { return '<option>' + esc(s) + '</option>'; }).join('') + '</select></label>'
      + '<label>What is wrong<input id="kWhy" data-keep maxlength="120" placeholder="e.g. door jammed, lift broken"></label></div>'
      + '<label class="check"><input type="checkbox" id="kDanger" data-keep><span>It is dangerous there (smoke, collapse): nobody is sent there unless a person decides it</span></label>'
      + '<div class="sub">For a fire raise the alarm instead: it also sends a unit to check and proposes the evacuation.</div>'
      + '<button class="btn-primary">Mark this place</button></form>';
  }
  function vEmergency() {
    var o = S.ov, p = S.preview, active = o.evacuation;
    var showRows = p ? p.rows.filter(function (r) { return r.inZone || parseInt(r.people, 10) > 0; }) : [];
    showRows.sort(function (x, y) { return (x.exit === '-' ? 0 : 1) - (y.exit === '-' ? 0 : 1); });   // first where there is no way out
    var rows = p && p.rows.length ? (p.clearMinutes ? '<div class="clear-est">Estimated time until everyone in the zone is out: <b>' + p.clearMinutes + ' min</b><span class="sub"> - from walking times, exit flows and corridor capacities in the venue file; people present now</span></div>' : '')
      + (hasMap() ? venueMap(p.rows) : '')
      + '<div class="tbl-wrap"><table><thead><tr><th>From</th><th>Exit</th><th>Route</th><th>Walk</th><th>People</th><th>All out</th></tr></thead><tbody>' + showRows.map(function (r) {
      if (r.exit === '-') return '<tr class="stuck"><td><b>' + esc(r.from) + '</b>' + (r.inZone ? ' ' + pill('HIGH', 'in zone') : '') + (r.alone ? ' ' + pill('CRITICAL', 'NO UNIT THERE') : '') + '</td><td>' + pill('CRITICAL', 'NO WAY OUT') + '</td><td class="srv" colspan="2">' + esc(r.path) + '</td><td>' + fmt(parseInt(r.people, 10) || 0) + '</td><td>-</td></tr>';
      return '<tr><td><b>' + esc(r.from) + '</b>' + (r.inZone ? ' ' + pill('HIGH', 'in zone') : '') + (r.alone ? ' ' + pill('CRITICAL', 'NO UNIT THERE') : '') + '</td><td><span class="exit-tag">' + esc(r.exit) + '</span></td><td class="sub">' + esc(String(r.path).replace(/^\[|\]$/g, '')) + '</td><td>' + esc(r.min) + ' min</td>'
        + '<td>' + fmt(parseInt(r.people, 10) || 0) + '</td><td>' + (r.clear && r.clear !== '-' && p.clearMinutes ? '~' + esc(r.clear) + ' min' : '-') + '</td></tr>';
    }).join('') + '</tbody></table></div>' : '<div class="empty">' + (p ? 'No plan: the venue has no exits defined or the zone is unknown.' : 'Choose a zone and press Preview to see where everyone would be sent.') + '</div>';
    var prop = proposals().map(function (x) {
      return '<section class="card" style="border-color:' + cssVar('CRITICAL') + '"><div class="card-head"><div><h2>Evacuation PROPOSED for ' + esc(x.zone) + '</h2><span class="sub srv">' + esc(x.reason) + ' (since ' + esc(x.time) + '). The system never starts an evacuation by itself.</span></div>'
        + '<div class="actions">' + proposalButtons(x, true) + '</div></div></section>';
    }).join('');
    var running = (o.evacuations || []).map(function (z) {
      return '<div class="task"><b>' + esc(z.zone) + '</b><span class="sub">ordered by ' + esc(z.by) + ' at ' + esc(z.since) + '</span>'
        + (o.evacuations.length > 1 ? '<div class="actions"><button class="btn sm" data-act="evacend" data-arg="' + esc(z.zone) + '">End this zone only</button></div>' : '') + '</div>';
    }).join('');
    var form = '<form class="form" data-form="preview"><div class="inline"><label>' + (active ? 'Another zone' : 'Zone') + '<select id="eZone" data-keep>' + zoneOptions(S.zone) + '</select></label><button type="submit" class="btn">Preview plan</button>'
      + '<button type="button" class="btn-sos" data-act="evacstart"' + (S.zone ? '' : ' disabled') + '>' + (active ? 'Extend the evacuation' : 'Start evacuation') + '</button></div></form>'
      + (p && p.preview ? '<div class="clear-est">Preview with ' + esc(p.zone) + '. Nothing has been sent yet.</div>' : '');
    return prop + '<div class="row"><section class="card sos-card narrow"><div><h2>' + icon(I.incidents, 18) + ' SOS - someone needs help now</h2><div class="sub">Creates a CRITICAL incident and sends the nearest free units within ' + 5 + ' minutes straight away.</div></div>'
      + '<form class="form" data-form="sos"><label>Who needs help<select id="sUnit" data-keep data-caller="sArea">' + callers('Somebody else, or not known') + '</select></label>'
      + '<label>Where<select id="sArea" data-keep required>' + areaOptions('') + '</select></label><label>What is happening<input id="sText" data-keep maxlength="300" placeholder="e.g. person collapsed near gate A4"></label>'
      + '<button class="btn-white">Send SOS</button></form></section>'
      + '<section class="card wide"><div class="card-head"><div><h2>Evacuation plan</h2><span class="sub">' + (active ? 'Evacuation of <b>' + esc(active) + '</b> is in progress. Units in the zone guide people to their exit; others keep exits clear.' : 'Preview first: every public area is sent to its nearest exit outside the zone, by a route that avoids the zone.') + '</span></div>'
      + (active ? pill('HIGH', 'IN PROGRESS') : '') + '</div>'
      + (active ? running + '<div class="actions"><button class="btn-green" data-act="evacend">' + icon(I.check, 16) + ' End evacuation</button></div>' : '')
      + form + rows + '</section></div>'
      + '<div class="row"><section class="card wide">' + signsCard() + '</section><section class="card narrow"><h2>' + icon(I.incidents, 18) + ' Alarm input</h2>'
      + '<div class="sub">For a fire or other alarm panel without a connection (panels can POST /api/alarm). A unit is sent to check at once and an evacuation of the sector is proposed.</div>'
      + '<form class="form" data-form="alarm"><div class="inline"><label>Where<select id="aArea" data-keep required>' + areaOptions('') + '</select></label><label>Alarm<input id="aText" data-keep value="Fire alarm" maxlength="120"></label></div>'
      + '<button class="btn-sos">Raise alarm</button></form></section></div>'
      + '<section class="card">' + blockedCard() + '</section>'
      + '<section class="card"><h2>Broadcast to every unit</h2><form class="form" data-form="broadcast"><div class="inline"><label>Message<input id="bcText" data-keep required maxlength="300" placeholder="Sent to every device and the radio gateway"></label><button class="btn-primary">Send broadcast</button></div></form></section>';
  }

  // ---------- alerts ----------
  function vAlerts() {
    var kinds = {}, f = S.alertFilter;
    S.alerts.forEach(function (a) { kinds[a.kind] = (kinds[a.kind] || 0) + 1; });
    var list = S.alerts.filter(function (a) { return f === 'ALL' || a.kind === f; });
    return '<div class="chips"><button class="chip k-NORMAL' + (f === 'ALL' ? ' sel' : '') + '" data-act="alf" data-arg="ALL">All <b>' + S.alerts.length + '</b></button>'
      + Object.keys(kinds).sort().map(function (k) { return '<button class="chip k-' + (AKIND[k] || ['GRAY'])[0] + (f === k ? ' sel' : '') + '" data-act="alf" data-arg="' + k + '">' + k.replace('_', ' ') + ' <b>' + kinds[k] + '</b></button>'; }).join('') + '</div>'
      + '<section class="card"><div class="card-head"><h2>Newest ' + S.alerts.length + ' alerts</h2><span class="sub">Older alerts are in the reports and the database</span></div><div>' + (list.map(alertRow).join('') || none('alerts', 'No alerts of this kind.')) + '</div></section>';
  }

  // ---------- lost persons ----------
  function lostCategory() { var c = S.venue.categories.filter(function (c) { return (c.skill || '').toLowerCase() === 'lost-person'; })[0]; return c ? c.code : null; }
  function vLost() {
    var cat = lostCategory();
    var cards = S.lost.map(function (l) {
      var k = l.found ? 'LOW' : 'VIOLET';
      return '<section class="card unit" style="border-top:3px solid ' + cssVar(k) + '"><div class="unit-head"><span class="u-av" style="background:' + cssVar(k) + '">I' + l.id + '</span>'
        + '<span class="u-name"><b>' + said(l.details) + '</b><span class="sub">last seen ' + esc(l.area) + ' (' + esc(l.areaName) + ') - ' + esc(l.reported) + '</span></span>'
        + pill(l.found ? 'LOW' : 'CRITICAL', l.found ? 'FOUND' : 'MISSING ' + l.minutes + ' min') + '</div>'
        + (l.found ? '<div class="task"><b>Found at ' + esc(l.foundWhere) + ' by ' + esc(l.foundBy) + '</b><span class="sub">Bring to ' + esc(l.meeting) + ', check identity with the reporter, then resolve.</span></div>'
          : '<div class="task"><span class="sub">Search area (' + l.radius + ' min walk, widens every ' + S.venue.rules.lostWiden + ' min)</span><span>' + l.search.map(function (s) { return '<span class="pill k-VIOLET" style="margin:2px">' + esc(s) + '</span>'; }).join('') + '</span></div>')
        + '<dl class="kv"><dt>Meeting point</dt><dd>' + esc(l.meeting) + '</dd><dt>On the case</dt><dd>' + esc(l.unit || 'waiting for a unit') + '</dd>' + (l.contact ? '<dt>Reporter</dt><dd>' + said(l.contact) + (l.language ? ' (' + esc(l.language) + ')' : '') + '</dd>' : '') + '</dl>'
        + '<div class="actions">' + (l.found ? '' : '<button class="btn-green" data-act="foundopen" data-arg="' + l.id + '">Person found...</button>') + '<button class="btn" data-act="inc" data-arg="' + l.id + '">Open case</button></div></section>';
    }).join('');
    return '<div class="row"><section class="card wide"><h2>Report a lost person</h2><div class="sub">A lookout with the description goes to every unit at once, units at exits check people leaving, the search area widens every '
      + S.venue.rules.lostWiden + ' min, and the case is escalated at 15 and 30 min. Children and vulnerable adults are handled as CRITICAL.</div>'
      + (cat ? '<form class="form" data-form="lostreport"><div class="inline"><label>Last seen at<select id="lArea" data-keep required>' + areaOptions('') + '</select></label><label>Reporter contact<input id="lContact" data-keep maxlength="120" placeholder="phone or where they wait"></label><label>Language<input id="lLang" data-keep maxlength="40" placeholder="optional"></label></div>'
        + '<label>Description<textarea id="lDetails" data-keep required maxlength="400" placeholder="Age, clothes, hair, language, who they were with"></textarea></label><button class="btn-primary">Send lookout</button></form>' : none('file', 'This venue has no lost-person category.'))
      + '</section><section class="card narrow"><h2>Found someone?</h2><div class="sub">For a person found alone. They are recorded as found, a unit looks after them, and open cases are listed to compare.</div>'
      + '<form class="form" data-form="foundperson"><label>Where<select id="fpArea" data-keep required>' + areaOptions('') + '</select></label><label>Description<textarea id="fpDetails" data-keep required maxlength="380" placeholder="Age, clothes, what they say"></textarea></label>'
      + '<button class="btn">Record found person</button></form></section></div>'
      + (cards ? '<div class="units lostgrid">' + cards + '</div>' : '<section class="card">' + none('lost', 'No open lost-person cases.') + '</section>');
  }
  function foundDialog(id) {
    var l = S.lost.filter(function (x) { return x.id === id; })[0];
    modal('blue', 'I' + id + ' found', l ? l.details : '', '<form class="form" data-form="found" data-arg="' + id + '"><label>Found at<select id="fdArea" required>' + areaOptions('') + '</select></label>'
      + '<div class="sub">The lookout stops for every unit and the person is brought to ' + esc(l ? l.meeting : 'the meeting point') + '.</div>'
      + '<div class="dialog-foot"><button type="button" class="btn" data-act="close">Cancel</button><button class="btn-green">Mark found</button></div></form>');
  }
  // true while the screen is in Arabic (see i18n.js); long generated sentences are written in Arabic directly
  function arabic() { return !!(window.cwLang && window.cwLang.get() === 'ar'); }
  function rulesCardAr(r) {
    var on = function (b) { return b ? 'مفعّل' : 'متوقف'; };
    var cc = S.ov.countCheck;
    return '<section class="card"><div class="card-head"><div><h2>Automatic rules</h2><span class="sub">They act while automatic dispatch is ON (sensor checks, shifts and handover reports always run).</span></div>'
      + '<button class="btn" data-act="handover">' + icon(I.review, 16) + ' Handover report now</button></div><dl class="kv">'
      + '<dt>Sensor checks</dt><dd>تُعد البيانات قديمة بعد ' + r.stale + ' دقيقة بلا قراءة؛ ويُشك في العدد إذا قفز أكثر من ' + r.jump + '% من السعة خلال دقيقة</dd>'
      + '<dt>Follow-through</dt><dd>تذكير بعد ' + r.onscene + ' دقيقة من التأكيد دون الوصول، ودعم بعد ' + 2 * r.onscene + ' دقيقة؛ وحدة بديلة بعد ' + r.maxwait + ' دقيقة انتظار؛ تُغلق بلاغات الحشد التلقائية بعد ' + r.autoclose + ' دقيقة دون المرتفع</dd>'
      + '<dt>Count check</dt><dd>' + (cc ? 'المناطق ' + fmt(cc.counted) + '، البوابات ' + fmt(cc.expected) + ' (الفرق ' + fmt(cc.difference) + ')' + (cc.ok ? '' : ' - <b>لا تتطابق</b>')
        + ' <button class="btn sm" data-act="countreset">Reset after a recount</button>' : 'غير مستخدمة (لا يرسل أي عداد بوابات دخولاً أو خروجاً)') + '</dd>'
      + '<dt>Reinforcement</dt><dd>' + (r.reinforceCritical ? 'تحصل المنطقة المزدحمة على ' + r.reinforceHigh + ' وحدات عند المرتفع و' + r.reinforceCritical + ' عند الحرج ('
        + esc((r.reinforceSkills.length ? r.reinforceSkills : ['crowd-control', 'security']).map(T).join('، ')) + ' أولاً؛ عند المرتفع فقط الوحدات ضمن ' + (r.reinforceMax ? r.reinforceMax + ' دقيقة مشي' : 'أي مسافة') + '، وعند الحرج من أي مسافة)؛ وتعود إلى مواقعها بعد ' + r.reinforceHold + ' دقيقة من الهدوء' : 'متوقف') + '</dd>'
      + '<dt>Crowd flow</dt><dd>إيقاف التدفق ' + on(r.holdflow) + '؛ إرسال الوحدات مسبقاً ' + (r.preposition ? 'للمناطق التي ستصبح حرجة خلال ' + r.preposition + ' دقيقة' : 'متوقف') + '؛ تغطية القطاعات ' + on(r.cover) + '</dd>'
      + '<dt>Evacuation</dt><dd>يُقترح بعد ' + r.propose + ' دقيقة من الحرج مع الارتفاع، أو عند إنذار؛ ولا يبدؤه إلا ضابط</dd>'
      + '<dt>Lost persons</dt><dd>نطاق البحث ' + r.lostRadius + ' دقيقة مشي، ويتسع كل ' + r.lostWiden + ' دقيقة؛ نقطة التجمع ' + esc(r.meeting || 'مكان البلاغ') + '</dd>'
      + '<dt>Public messages</dt><dd>المسودات ' + on(r.signs) + ' (تتطلب اعتماداً)</dd>'
      + '<dt>Scheduled peaks</dt><dd>' + (r.events.length ? r.events.map(function (e) { return esc(e.time + ' ' + e.name + ' (' + e.zone + '، ' + e.minutes + ' دقيقة)'); }).join('؛ ') : 'لا يوجد') + '</dd>'
      + '<dt>Shift changes</dt><dd>' + esc(r.shifts.join('، ') || 'لا يوجد') + ' - يُكتب تقرير تسليم عند كل تبديل</dd></dl></section>';
  }
  function rulesCard(r) {
    if (!r) return '';
    if (arabic()) return rulesCardAr(r);
    var on = function (b) { return b ? 'on' : 'off'; };
    return '<section class="card"><div class="card-head"><div><h2>Automatic rules</h2><span class="sub">They act while automatic dispatch is ON (sensor checks, shifts and handover reports always run).</span></div>'
      + '<button class="btn" data-act="handover">' + icon(I.review, 16) + ' Handover report now</button></div><dl class="kv">'
      + '<dt>Sensor checks</dt><dd>stale after ' + r.stale + ' min without data; suspect if a count jumps more than ' + r.jump + '% of capacity within a minute</dd>'
      + '<dt>Follow-through</dt><dd>reminder ' + r.onscene + ' min after acknowledging without arriving, backup at ' + 2 * r.onscene + ' min; stand-in after ' + r.maxwait + ' min waiting; automatic crowd incidents close after ' + r.autoclose + ' min below HIGH</dd>'
      + '<dt>Count check</dt><dd>' + (S.ov.countCheck ? 'areas ' + fmt(S.ov.countCheck.counted) + ', gates ' + fmt(S.ov.countCheck.expected) + ' (difference ' + fmt(S.ov.countCheck.difference) + ')'
        + (S.ov.countCheck.ok ? '' : ' - <b>do not add up</b>') + ' <button class="btn sm" data-act="countreset">Reset after a recount</button>' : 'not in use (no gate counter sends people in or out of the venue)') + '</dd>'
      + '<dt>Reinforcement</dt><dd>' + (r.reinforceCritical ? 'a crowded area gets ' + r.reinforceHigh + ' units at HIGH and ' + r.reinforceCritical + ' at CRITICAL ('
        + esc((r.reinforceSkills.length ? r.reinforceSkills : ['crowd-control', 'security']).join(', ')) + ' first; at HIGH only units within ' + (r.reinforceMax ? r.reinforceMax + ' min walk' : 'any distance') + ', at CRITICAL any distance); they return to their posts ' + r.reinforceHold + ' min after it calms' : 'off') + '</dd>'
      + '<dt>Crowd flow</dt><dd>hold flow ' + on(r.holdflow) + '; units sent ahead ' + (r.preposition ? 'for areas CRITICAL within ' + r.preposition + ' min' : 'off') + '; sector cover ' + on(r.cover) + '</dd>'
      + '<dt>Evacuation</dt><dd>proposed after ' + r.propose + ' min CRITICAL and rising, or on an alarm; only an officer starts it</dd>'
      + '<dt>Lost persons</dt><dd>search ' + r.lostRadius + ' min walk, widening every ' + r.lostWiden + ' min; meeting point ' + esc(r.meeting || 'where reported') + '</dd>'
      + '<dt>Public messages</dt><dd>drafts ' + on(r.signs) + ' (approval needed)</dd>'
      + '<dt>Scheduled peaks</dt><dd>' + (r.events.length ? r.events.map(function (e) { return esc(e.time + ' ' + e.name + ' (' + e.zone + ', ' + e.minutes + ' min)'); }).join('; ') : 'none') + '</dd>'
      + '<dt>Shift changes</dt><dd>' + esc(r.shifts.join(', ') || 'none') + ' - a handover report is written at each</dd></dl></section>';
  }
  function handoverDialog() {
    var opt = { headers: auth() };
    cwFetch('/api/handover', opt).then(function (r) { return r.text(); }).then(function (t) {
      modal('blue', 'Handover report', 'Current situation for the officer coming on watch',
        '<pre class="mono" style="white-space:pre-wrap;max-height:60vh;overflow:auto;margin:0">' + esc(t) + '</pre><div class="dialog-foot"><button class="btn" data-act="close">Close</button>'
        + '<a class="btn-primary" download="handover.txt" href="data:text/plain;charset=utf-8,' + encodeURIComponent(t) + '">Download</a></div>');
      $('modal').querySelector('.dialog').style.maxWidth = '760px';
    }).catch(fail);
  }

  // ---------- settings ----------
  function vSettings() {
    var v = S.venue, o = S.ov;
    return '<div class="row"><section class="card narrow"><h2>Supervision</h2><dl class="kv"><dt>On watch</dt><dd>' + esc(o.officer || 'nobody') + '</dd><dt>Status</dt><dd>' + esc(o.officerStatus) + '</dd><dt>Check-in every</dt><dd>' + v.supervisionMinutes + ' min</dd></dl>'
      + '<button class="btn-primary" data-act="checkin">' + icon(I.check, 16) + ' Check in as ' + esc(S.officer) + '</button>'
      + '<label class="switch"><input type="checkbox" id="autoSw" data-act="auto"' + (o.automation ? ' checked' : '') + '> Automatic dispatch ' + (o.automation ? 'ON' : 'OFF') + '</label>'
      + '<div class="sub">' + esc(o.autoRule ? 'Rule: send ' + o.autoRule : 'This venue has no automatic dispatch rule.') + ' Switching it is logged with your name.</div></section>'
      + '<section class="card wide"><h2>' + esc(v.name) + ' <span class="sub">' + esc(v.code) + '</span></h2><dl class="kv"><dt>Crowd levels</dt><dd>MODERATE from ' + v.thresholds[0] + '%, HIGH from ' + v.thresholds[1] + '%, CRITICAL from ' + v.thresholds[2] + '%</dd>'
      + '<dt>Acknowledge within</dt><dd>' + v.ackMinutes + ' min, then the task is sent again</dd><dt>Archive after</dt><dd>' + v.archiveMinutes + ' min resolved</dd>'
      + '<dt>Radio gateway</dt><dd>' + (v.gateway ? 'configured' : 'not configured') + '</dd><dt>Exits</dt><dd>' + esc(v.exits.join(', ') || 'none') + '</dd><dt>Sectors</dt><dd>' + esc(v.sectors.join(', ')) + '</dd></dl>'
      + '<div class="sub">These settings come from the venue file. Edit it and restart to change them.</div></section></div>'
      + rulesCard(v.rules)
      + '<section class="card"><h2>Incident categories</h2><div class="tbl-wrap"><table><thead><tr><th>Code</th><th>Label</th><th>Priority</th></tr></thead><tbody>'
      + v.categories.map(function (c) { return '<tr><td class="mono">' + esc(c.code) + '</td><td>' + esc(c.label) + '</td><td>' + pill(PRI[c.priority], c.priority) + '</td></tr>'; }).join('') + '</tbody></table></div></section>'
      + toolsCard()
      + accessCard()
      + '<section class="card"><h2>This browser</h2><div class="actions"><button class="btn" data-act="theme">Switch light or dark</button><button class="btn" data-act="logout">Sign out and forget the key</button><a class="btn" href="/classic">Plain dashboard</a></div></section>';
  }

  // ---------- users, scout device codes and audit log ----------
  function toolsCard() {
    var o = S.ov, h = o.heat;
    return '<div class="row"><section class="card narrow"><h2>Weather and heat stress</h2>'
      + (h ? '<div><b>Heat index ' + h.index + '&deg;C</b> - ' + esc(h.band) + '<div class="sub">' + h.temp + '&deg;C, ' + h.humidity + '% humidity. Outdoor areas: ' + esc(h.outdoor.join(', ') || 'none') + '</div></div>' : '<div class="sub">No reading in the last 3 hours. A weather station can send it as a count line (weather,38,40) or enter it here.</div>')
      + '<form class="form" data-form="weather"><div class="inline"><label>Temperature &deg;C<input id="wT" type="number" step="0.1" required data-keep></label><label>Humidity %<input id="wH" type="number" min="0" max="100" required data-keep></label></div><button class="btn">Record</button></form></section>'
      + '<section class="card narrow"><h2>Visitor help page</h2><div class="sub">Visitors scan a QR code in an area and report a lost person, someone unwell or a person they found - in English or Arabic, without an app. Print one code per area.</div>'
      + '<div class="actions"><button class="btn-primary" data-act="qr">Print help QR codes</button><a class="btn" href="/help" target="_blank" rel="noopener">Open the help page</a></div></section>'
      + (S.token ? '<section class="card narrow"><h2>Your password</h2><form class="form" data-form="mypw"><label>Current password<input id="pwOld" type="password" autocomplete="current-password" required></label>'
        + '<label>New password (at least 8 characters)<input id="pwNew" type="password" autocomplete="new-password" minlength="8" required></label><button class="btn">Change password</button></form></section>' : '')
      + '</div>' + (can('ADMIN') ? privacyCard() : '');
  }
  function privacyCard() {
    var p = S.privacy;
    return '<section class="card"><h2>Personal data requests</h2><div class="sub">Under data-protection law (PDPL, GDPR) a person may ask for a copy of their data or for it to be deleted. Search by name, phone or e-mail; export what is found, or erase it - the rest of each record stays for statistics. That someone searched or erased is in the audit log, what they searched for is not.</div>'
      + '<form class="form" data-form="privacy"><div class="inline"><label>Name, phone or e-mail<input id="pvFind" minlength="3" required data-keep></label><button class="btn">Search</button></div></form>'
      + (p ? '<div class="tbl-wrap"><table><thead><tr><th></th><th>Incident</th><th>Where</th><th>Details</th><th>Contact</th></tr></thead><tbody>'
        + (p.incidents.length ? p.incidents.map(function (i) { return '<tr><td><input type="checkbox" class="pv-id" value="' + i.id + '" aria-label="Select I' + i.id + '"></td><td>I' + i.id + ' ' + esc(i.category) + '<div class="sub">' + esc(i.reported) + ' - ' + esc(i.where) + '</div></td><td>' + esc(i.area) + '</td><td>' + said(i.details) + '</td><td>' + said(i.contact || '') + '</td></tr>'; }).join('')
          : '<tr><td colspan="5">Nothing found in incidents.</td></tr>') + '</tbody></table></div>'
        + (p.incomplete ? '<div class="warn-line srv">This answer is NOT complete: ' + esc(p.incomplete) + '</div>' : '')
        + '<div class="sub">' + p.messages.length + ' message(s) and ' + p.elsewhere.length + ' other text(s) found as well.</div>'
        + (p.elsewhere.length ? '<div class="tbl-wrap"><table><thead><tr><th>Where</th><th>Time</th><th>Text</th></tr></thead><tbody>' + p.elsewhere.map(function (x) { return '<tr><td>' + esc(x.where) + '</td><td>' + esc(String(x.time || '').replace('T', ' ')) + '</td><td>' + said(x.text) + '</td></tr>'; }).join('') + '</tbody></table></div>' : '')
        + '<div class="actions"><button class="btn" data-act="pv-export">Export as a file</button><button class="btn" data-act="pv-erase">Erase the selected</button><button class="btn" data-act="pv-erase-text">Erase this text everywhere</button></div>'
        + '<div class="sub">Erasing an incident also clears its messages, photos and every text that repeats it. Erasing the text itself clears it wherever it stands, also where it belongs to another incident.</div>' : '')
      + '</section>';
  }
  function accessCard() {
    if (!S.logins && S.token === '') {
      if (!can('OFFICER')) return '';
    }
    var units = S.units.map(function (u) { return '<option>' + esc(u.id) + '</option>'; }).join('');
    var h = '<section class="card"><h2>Users and access</h2>'
      + (S.token ? '<div class="sub">Signed in as ' + esc(S.officer) + ' <span class="role-tag">' + esc(S.role) + '</span></div>' : '')
      + '<div class="sub">Every change made here or on the network is recorded with the name of the person who made it.</div>';
    if (S.token) {
      h += '<h2>Two-step sign-in</h2>' + (S.me && S.me.twoStep && S.me.twoStepRequired
        ? '<div class="sub">On, and required for your role: signing in also needs the code from your authenticator app. If the phone is lost, an administrator can reset it.</div>'
        : S.me && S.me.twoStep
        ? '<div class="sub">On: signing in also needs the code from your authenticator app.</div><form class="form" data-form="twostepoff"><div class="inline"><label>Current code<input id="tsOff" inputmode="numeric" maxlength="6"></label><button class="btn">Switch off</button></div></form>'
        : S.twoStep
          ? '<div class="sub">Add CrowdWatch to an authenticator app (Google Authenticator, Microsoft Authenticator, Aegis ...) with this key, or open the link on the phone, then enter the code the app shows.</div>'
            + '<div><span class="code-big">' + esc(S.twoStep.secret.replace(/(.{4})/g, '$1 ').trim()) + '</span></div><div class="sub"><a href="' + esc(S.twoStep.link) + '">Open in the authenticator app</a></div>'
            + '<form class="form" data-form="twostepok"><div class="inline"><label>Code from the app<input id="tsCode" inputmode="numeric" maxlength="6" data-keep></label><button class="btn-primary">Switch on</button></div></form>'
          : '<div class="sub">Off. With it on, signing in needs a 6-digit code from an app on your phone as well as the password, so a stolen password is not enough. Required for officers and administrators.</div>'
            + '<div class="actions"><button class="btn" data-act="twostep">Set up two-step sign-in</button></div>');
    }
    if (can('OFFICER')) {
      h += '<h2>Scout device codes</h2><div class="sub">Each scout phone gets its own code that only works for its unit. A new code cancels the old one.</div>'
        + '<form class="form" data-form="devcode"><div class="inline"><label>Unit<select id="dcUnit" data-keep>' + units + '</select></label>'
        + '<button class="btn-primary">Issue new code</button><button type="button" class="btn" data-act="devrevoke">Cancel code</button></div></form>'
        + '<div class="actions"><button class="btn" data-act="audit">Show audit log</button><button class="btn" data-act="auditcheck">Check audit log</button></div>';
      if (S.auditCheck) h += '<div class="sub ' + (S.auditCheck.intact ? '' : 'bad') + '">' + esc(S.auditCheck.intact ? S.auditCheck.message : 'Audit log changed: ' + S.auditCheck.problems.join('; ')) + '</div>';
      if (S.audit) h += '<div class="tbl-wrap audit"><table><thead><tr><th>Time</th><th>User</th><th>Role</th><th>Action</th><th>Result</th><th>Details</th></tr></thead><tbody>'
        + (S.audit.length ? S.audit.map(function (e) {
          return '<tr><td class="mono">' + esc(e.time.replace('T', ' ')) + '</td><td>' + esc(e.user) + '</td><td>' + esc(e.role) + '</td><td class="mono">' + esc(e.action) + '</td><td class="' + (e.ok ? '' : 'bad') + '">' + (e.ok ? 'OK' : 'REFUSED') + '</td><td>' + esc(e.summary) + '</td></tr>';
        }).join('') : '<tr><td colspan="6">none yet</td></tr>') + '</tbody></table></div>';
    }
    if (can('ADMIN') && S.logins !== null) {
      h += '<h2>Users</h2>' + (S.users ? '<div class="tbl-wrap"><table><thead><tr><th>User name</th><th>Role</th><th>Can sign in</th><th>Two-step</th></tr></thead><tbody>' + S.users.map(function (u) {
          return '<tr><td class="mono">' + esc(u.name) + (u.directory ? ' <span class="pill k-NORMAL">directory</span>' : '') + '</td><td>' + esc(u.role) + (u.role !== 'OPERATOR' && !u.twoStep ? ' <span class="pill k-MODERATE">two-step not set up</span>' : '') + '</td><td>' + (u.active ? 'OK' : '-') + '</td><td>' + (u.twoStep ? 'on' : '-') + '</td></tr>';
        }).join('') + '</tbody></table></div>' : '')
        + '<form class="form" data-form="user"><div class="inline"><label>User name<input id="uName" data-keep required autocapitalize="none"></label>'
        + '<label>Role<select id="uRole" data-keep>' + ['OPERATOR', 'OFFICER', 'ADMIN'].map(function (r) { return '<option value="' + r + '">' + r + '</option>'; }).join('') + '</select></label></div>'
        + '<div class="inline"><label>Password<input id="uPass" type="password" autocomplete="new-password" placeholder="empty keeps the current password"></label>'
        + '<label class="switch"><input type="checkbox" id="uActive" data-keep checked> Can sign in</label><label class="switch"><input type="checkbox" id="uTsOff" data-keep> Switch two-step off (lost phone)</label>'
        + '<label class="switch"><input type="checkbox" id="uDir" data-keep> Signs in with the company directory (LDAP / Active Directory)</label></div><button class="btn-primary">Save user</button></form>'
        + '<form class="form" data-form="ureset"><div class="inline"><label>Forgot password: user name<input id="urName" required data-keep></label><button class="btn">Make a reset code</button></div></form>';
    }
    return h + '</section>';
  }
  function loadMe() { return api('/api/me').then(function (me) { S.me = me; }).catch(function () { }); }
  function loadUsers() { if (!can('ADMIN')) return Promise.resolve(); return api('/api/users').then(function (u) { S.users = Array.isArray(u) ? u : null; }).catch(function () { S.users = null; }); }

  // ---------- messages with scouts ----------
  function photoImg(id) {
    if (S.photoUrl[id]) return '<img class="msg-photo" src="' + S.photoUrl[id] + '" alt="Photo from the unit">';
    S.photoUrl[id] = 'about:blank';
    cwFetch('/api/photo?id=' + id, { headers: auth() }, 60).then(function (r) { return r.ok ? r.blob() : null; }).then(function (b) {
      if (!b) return;
      S.photoUrl[id] = URL.createObjectURL(b);
      document.querySelectorAll('#modal [data-photo="' + id + '"]').forEach(function (e) { e.outerHTML = photoImg(id); });   // the open window
      render();
    }).catch(function () { delete S.photoUrl[id]; });   // again with the next look
    return '<span class="sub" data-photo="' + id + '">loading photo...</span>';
  }
  function messagesBlock(list, form) {
    return '<h2>Messages</h2><div class="msgs">' + (list.length ? list.map(function (x) {
      return '<div class="msg ' + (x.fromUnit ? 'in' : 'out') + '"><div class="sub">' + esc(x.time.replace('T', ' ').substring(11, 16)) + ' - ' + esc(x.fromUnit ? x.unit : x.by) + '</div>' + said(x.text)
        + (x.photo && S.photoUrl[x.id] !== 'about:blank' ? photoImg(x.id) : x.photo ? '<span class="sub">photo</span>' : '') + '</div>';
    }).join('') : '<div class="sub">No messages yet.</div>') + '</div>' + form;
  }
  function unitMessages(id) {
    api('/api/messages?unit=' + encodeURIComponent(id)).then(function (list) {
      list = Array.isArray(list) ? list : [];
      // load the photos first, so the window shows them straight away
      return Promise.all(list.filter(function (x) { return x.photo && !S.photoUrl[x.id]; }).map(function (x) {
        return cwFetch('/api/photo?id=' + x.id, { headers: auth() }, 5).then(function (r) { return r.ok ? r.blob() : null; }).then(function (b) { if (b) S.photoUrl[x.id] = URL.createObjectURL(b); })
          .catch(function () { });   // the texts are not kept back by a photo
      })).then(function () { return list; });
    }).then(function (list) {
      modal('blue', 'Messages with ' + id, 'Texts and photos between the unit and the control room',
        messagesBlock(Array.isArray(list) ? list : [], '<form class="form" data-form="umsg" data-arg="' + esc(id) + '"><label>Message<input id="mText" maxlength="300" required></label>'
          + '<div class="dialog-foot"><button type="button" class="btn" data-act="close">Close</button><button class="btn-primary">Send</button></div></form>'));
    }).catch(fail);
  }

  // ---------- reports ----------
  function isoDay(d) { return d.toISOString().substring(0, 10); }
  function vReports() {
    var r = S.rep && S.rep.data, today = new Date(), weekAgo = new Date(Date.now() - 6 * 86400000);
    var head = '<section class="card"><div class="card-head"><div><h2>Reports</h2><span class="sub">Busiest times, incidents, how quickly units acknowledged and arrived, missed check-ins</span></div></div>'
      + '<form class="form" data-form="report-load"><div class="inline"><label>From<input id="rpFrom" type="date" data-keep value="' + (S.rep ? S.rep.from : isoDay(weekAgo)) + '"></label>'
      + '<label>To<input id="rpTo" type="date" data-keep value="' + (S.rep ? S.rep.to : isoDay(today)) + '"></label><button class="btn-primary">Show</button>'
      + '<button type="button" class="btn" data-act="report-csv">Download for Excel (CSV)</button><button type="button" class="btn" data-act="report-print">Print / save as PDF</button></div></form></section>';
    if (!r) return head + '<section class="card"><div class="empty">Choose the period and press Show.</div></section>';
    var k = function (label, v) { return '<div><div class="kpi-value">' + esc(v) + '</div><div class="sub">' + esc(label) + '</div></div>'; };
    var mx = Math.max.apply(null, r.hourly.concat([1]));
    return head + (r.notes || []).map(function (n) { return '<div class="warn-line srv">' + esc(n) + '</div>'; }).join('')
      + '<section class="card"><h2>Response</h2><div style="display:flex;gap:26px;flex-wrap:wrap">'
      + k('incidents', r.incidents) + k('automatic', r.automatic) + k('median minutes to acknowledge', r.ackMedian < 0 ? '-' : r.ackMedian)
      + k('90% acknowledged within (min)', r.ackP90 < 0 ? '-' : r.ackP90) + k('median minutes to on scene', r.sceneMedian < 0 ? '-' : r.sceneMedian)
      + k('90% on scene within (min)', r.sceneP90 < 0 ? '-' : r.sceneP90) + k('check-in overdue', r.overdue) + k('unit did not answer', r.noAnswer) + k('SOS', r.sos) + '</div></section>'
      + '<div class="row"><section class="card wide"><h2>Busiest areas</h2><div class="tbl-wrap"><table><thead><tr><th>Area</th><th>Peak</th><th>When</th><th>Busiest hour</th></tr></thead><tbody>'
      + (r.areas.length ? r.areas.map(function (a) { return '<tr><td><b>' + esc(a.id) + '</b><div class="sub">' + esc(a.name) + '</div></td><td>' + fmt(a.peak) + ' (' + a.peakPct + '%)</td><td>' + esc(a.peakAt) + '</td><td>' + esc(a.busiestHour) + ' (' + a.busiestPct + '%)</td></tr>'; }).join('')
        : '<tr><td colspan="4">No counts recorded in this period.</td></tr>') + '</tbody></table></div></section>'
      + '<section class="card narrow"><h2>People on site by hour</h2><div class="hours">' + r.hourly.map(function (v, h) {
        return '<div class="hr"><span class="sub">' + ('0' + h).slice(-2) + '</span><span class="mini" style="width:140px"><span class="bar" style="width:' + Math.round(v * 100 / mx) + '%;background:' + cssVar('NORMAL') + '"></span></span><span>' + fmt(v) + '</span></div>';
      }).join('') + '</div></section></div>'
      + '<div class="row"><section class="card narrow"><h2>Incidents per day</h2><div class="tbl-wrap"><table><tbody>' + (r.days.map(function (d) { return '<tr><td>' + esc(d.day) + '</td><td><b>' + d.incidents + '</b></td></tr>'; }).join('') || '<tr><td>none</td></tr>') + '</tbody></table></div></section>'
      + '<section class="card wide"><h2>By category</h2><div class="tbl-wrap"><table><thead><tr><th>Category</th><th>Incidents</th><th>Median to on scene</th></tr></thead><tbody>'
      + (r.categories.map(function (c) { return '<tr><td>' + esc(c.category) + '</td><td>' + c.incidents + '</td><td>' + (c.sceneMedian < 0 ? '-' : c.sceneMedian + ' min') + '</td></tr>'; }).join('') || '<tr><td colspan="3">none</td></tr>') + '</tbody></table></div></section></div>';
  }
  function reportUrl(fmtName) { return '/api/report?from=' + encodeURIComponent($('rpFrom').value) + '&to=' + encodeURIComponent($('rpTo').value) + '&format=' + fmtName; }
  function download(url, name) {
    return cwFetch(url, { headers: auth() }, 120).then(function (r) { if (!r.ok) throw new Error('HTTP ' + r.status); return r.blob(); }).then(function (b) {
      var a = document.createElement('a'); a.href = URL.createObjectURL(b); a.download = name; document.body.appendChild(a); a.click(); a.remove();
    }).catch(fail);
  }
  // opens a printable page; its Print button is wired from here, since the page itself may run no script
  function openPage(url) {
    var w = window.open('', '_blank');
    return cwFetch(url, { headers: auth() }, 120).then(function (r) { return r.text(); }).then(function (t) {
      var u = URL.createObjectURL(new Blob([t], { type: 'text/html' }));
      if (!w) { window.location = u; return; }
      w.location = u;
      var tries = 0, wire = setInterval(function () {
        try {
          var d = w.document, b = w.location.href === u && d.readyState === 'complete' && d.querySelector('[data-print]');
          if (b) { b.addEventListener('click', function () { w.print(); }); clearInterval(wire); }
        } catch (e) { }
        if (++tries > 100) clearInterval(wire);
      }, 100);
    }).catch(fail);
  }

  // ---------- replay ----------
  function localIso(d) { var z = new Date(d.getTime() - d.getTimezoneOffset() * 60000); return z.toISOString().substring(0, 16); }
  function vReplay() {
    var rp = S.rp, now = new Date();
    var head = '<section class="card"><div class="card-head"><div><h2>Replay</h2><span class="sub">How the crowd moved, minute by minute, with the alerts of the time - for reviews after an event (up to 24 hours at a time)</span></div></div>'
      + '<form class="form" data-form="replay-load"><div class="inline"><label>From<input id="rpS" type="datetime-local" data-keep value="' + (rp ? rp.fromIn : localIso(new Date(now - 3600000))) + '"></label>'
      + '<label>To<input id="rpE" type="datetime-local" data-keep value="' + (rp ? rp.toIn : localIso(now)) + '"></label><button class="btn-primary">Show</button></div></form></section>';
    if (!rp) return head + '<section class="card"><div class="empty">Choose the period and press Show.</div></section>';
    if (!rp.frames.length) return head + '<section class="card"><div class="empty">No counts were recorded in this period.</div></section>';
    var f = rp.frames[Math.min(rp.idx, rp.frames.length - 1)], people = 0, lv = { LOW: 0, MODERATE: 0, HIGH: 0, CRITICAL: 0 };
    Object.keys(f.areas).forEach(function (id) { people += f.areas[id][0]; lv[f.areas[id][1]]++; });
    var shown = rp.alerts.filter(function (a) { return a.time <= f.t + ':59'; }).slice(0, 8);
    return head + '<div class="row"><section class="card wide"><div class="card-head"><div id="rpHead"><h2>' + esc(f.t.replace('T', ' ')) + '</h2><span class="sub">' + fmt(people) + ' people on site - '
      + lv.HIGH + ' HIGH, ' + lv.CRITICAL + ' CRITICAL</span></div><div class="actions"><button class="btn" data-act="rp-play">' + (rp.timer ? 'Pause' : 'Play') + '</button>' + legend() + '</div></div>'
      + '<input id="rpSlider" type="range" min="0" max="' + (rp.frames.length - 1) + '" value="' + rp.idx + '" style="width:100%" aria-label="Minute">'
      + '<div id="rpMap">' + (hasMap() ? venueMap(null, f.areas) : lanes()) + '</div></section>'
      + '<section class="card narrow"><h2>Alerts until then</h2><div id="rpAlerts">' + (shown.map(alertRow).join('') || '<div class="empty">No alerts yet.</div>') + '</div></section></div>';
  }
  // everything but the slider itself, which somebody is moving
  function followSlider(idx) {
    S.rp.idx = idx;
    var now = document.createElement('div');
    now.innerHTML = vReplay();
    ['rpHead', 'rpMap', 'rpAlerts'].forEach(function (id) { cwPut($(id), now.querySelector('#' + id).innerHTML); });
  }

  // ---------- sites of a head office ----------
  function vSites() {
    var list = S.sitesData;
    if (!list) return '<section class="card"><div class="empty">Loading the sites...</div></section>';
    if (!list.length) return '<section class="card"><div class="empty">No sites yet. Add them on the server: java -jar CrowdWatch.jar --site add NAME http://address:8080 CONTROL-KEY</div></section>';
    return '<div class="units">' + list.map(function (x) {
      var o = x.overview;
      if (!o) return '<section class="card"><h2>' + esc(x.name) + '</h2>' + pill('CRITICAL', 'NOT ANSWERING') + '<div class="sub">' + esc(x.url) + ' - ' + esc(x.problem || '') + '</div></section>';
      var worst = o.levels.CRITICAL ? 'CRITICAL' : o.levels.HIGH ? 'HIGH' : o.levels.MODERATE ? 'MODERATE' : 'LOW';
      return '<section class="card"><div class="card-head"><h2>' + esc(x.name) + '</h2>' + pill(worst, worst) + '</div><div class="sub">' + esc(o.venue) + '</div>'
        + '<div style="display:flex;gap:18px;flex-wrap:wrap"><div><div class="kpi-value">' + fmt(o.people) + '</div><div class="sub">people</div></div>'
        + '<div><div class="kpi-value">' + (o.levels.HIGH + o.levels.CRITICAL) + '</div><div class="sub">areas HIGH or CRITICAL</div></div>'
        + '<div><div class="kpi-value">' + o.incidents.open + '</div><div class="sub">open incidents</div></div></div>'
        + (o.evacuation ? pill('HIGH', 'EVACUATING ' + o.evacuation) : '') + (o.drill ? pill('VIOLET', 'DRILL') : '')
        + '<div class="sub">Officer: ' + esc(o.officer || 'nobody') + (o.overdue ? ' - check-in OVERDUE' : '') + '</div><div><a class="btn" href="' + esc(x.url) + '" target="_blank" rel="noopener">Open this site</a></div></section>';
    }).join('') + '</div>';
  }

  // ---------- venue editor ----------
  function edPos(id) {
    if (S.ed.pos[id]) return S.ed.pos[id];
    var p = S.layout.areas.filter(function (a) { return a.id === id; })[0];
    return p ? [p.x, p.y, p.w, p.h] : null;
  }
  function vEditor() {
    if (!hasMap()) return '<section class="card"><div class="empty">This venue has no drawing (map: line), so there is nothing to place areas on. Add a map: line to the venue file first.</div></section>';
    if (!S.ed) { S.ed = { pos: {}, added: [], sel: null, text: null }; api('/api/venuefile').then(function (t) { S.ed.text = typeof t === 'string' ? t : t.message; }).catch(fail); }
    var L = S.layout, W = L.w, H = L.h, ids = L.areas.map(function (a) { return a.id; }).concat(S.ed.added.map(function (a) { return a.id; }));
    var svg = '<svg id="edMap" class="venue-map" viewBox="0 0 ' + W + ' ' + H + '" style="touch-action:none">' + (S.mapUrl ? '<image href="' + S.mapUrl + '" width="' + W + '" height="' + H + '"/>' : '<rect width="' + W + '" height="' + H + '" fill="' + cssVar('tint') + '"/>');
    ids.forEach(function (id) {
      var p = edPos(id), on = S.ed.sel === id, moved = !!S.ed.pos[id];
      svg += '<g data-ed="' + esc(id) + '"><rect x="' + p[0] + '" y="' + p[1] + '" width="' + p[2] + '" height="' + p[3] + '" rx="6" fill="' + cssVar(on ? 'NORMAL' : moved ? 'VIOLET' : 'LOW') + '" fill-opacity="0.3" stroke="' + cssVar(on ? 'NORMAL' : 'LOW') + '" stroke-width="' + (on ? 4 : 2) + '" style="cursor:move"/>'
        + '<text x="' + (p[0] + 6) + '" y="' + (p[1] + 18) + '" font-size="16" font-weight="800" fill="#fff" pointer-events="none">' + esc(id) + '</text>'
        + '<rect data-ed-size="' + esc(id) + '" x="' + (p[0] + p[2] - 14) + '" y="' + (p[1] + p[3] - 14) + '" width="14" height="14" fill="' + cssVar('NORMAL') + '" style="cursor:nwse-resize"/></g>';
    });
    svg += '</svg>';
    var p = S.ed.sel ? edPos(S.ed.sel) : null, at = p ? esc([S.ed.sel].concat(p.map(Math.round)).join(' ')) : '';   // numbers typed for another place are not kept
    return '<div class="row"><section class="card wide"><div class="card-head"><div><h2>Venue editor</h2><span class="sub">Drag an area to move it, drag its blue corner to resize it; click it to type exact numbers. Moved areas turn violet.</span></div></div>' + svg + '</section>'
      + '<section class="card narrow"><h2>' + (p ? esc(S.ed.sel) : 'No area selected') + '</h2>'
      + (p ? '<form class="form" data-form="ed-pos"><div class="inline"><label>x<input id="edX" data-of="' + at + '" type="number" value="' + Math.round(p[0]) + '"></label><label>y<input id="edY" data-of="' + at + '" type="number" value="' + Math.round(p[1]) + '"></label></div>'
        + '<div class="inline"><label>width<input id="edW" data-of="' + at + '" type="number" min="10" value="' + Math.round(p[2]) + '"></label><label>height<input id="edH" data-of="' + at + '" type="number" min="10" value="' + Math.round(p[3]) + '"></label></div><button class="btn">Apply</button></form>' : '<div class="sub">Click an area on the drawing.</div>')
      + '<h2>Add an area</h2><form class="form" data-form="ed-add"><div class="inline"><label>ID<input id="edId" required maxlength="20" placeholder="GATE-D" data-keep></label><label>Capacity<input id="edCap" type="number" min="1" required data-keep></label></div>'
      + '<label>Name<input id="edName" required maxlength="60" data-keep></label><div class="inline"><label>Sector<input id="edSector" required data-keep></label><label>Type<input id="edType" value="HALL" data-keep></label></div>'
      + '<label>Floor area m&sup2; (optional)<input id="edSize" type="number" min="1" data-keep></label><div class="sub">It appears in the middle of the drawing; drag it into place. Link it to its neighbours in the venue file (link: lines).</div><button class="btn">Add</button></form>'
      + '<h2>Save</h2><div class="sub">' + (Object.keys(S.ed.pos).length + S.ed.added.length) + ' change(s). The venue file gets new pos: lines (and area: lines for new areas); everything else stays as it is.</div>'
      + '<div class="actions"><button class="btn" data-act="ed-download">Download venue file</button><button class="btn-primary" data-act="ed-save">Save on the server</button></div></section></div>';
  }
  function editedVenueText() {
    var changed = Object.keys(S.ed.pos), lines = String(S.ed.text || '').split(/\r?\n/).filter(function (l) {
      var m = /^\s*(pos|shape):\s*(\S+)/i.exec(l);
      return !(m && changed.indexOf(m[2].toUpperCase()) >= 0);
    });
    var out = lines.join('\n').replace(/\s+$/, '') + '\n\n# set in the venue editor on ' + new Date().toISOString().substring(0, 16).replace('T', ' ') + '\n';
    S.ed.added.forEach(function (a) { out += 'area: ' + a.id + ' | ' + a.name + ' | ' + a.sector + ' | ' + a.type + ' | ' + a.capacity + '\n' + (a.size ? 'size: ' + a.id + ' ' + a.size + '\n' : ''); });
    changed.forEach(function (id) { var p = S.ed.pos[id]; out += 'pos: ' + id + ' ' + p.map(function (v) { return Math.round(v); }).join(' ') + '\n'; });
    return out;
  }
  // dragging in the editor
  function svgPoint(svg, e) { var pt = svg.createSVGPoint(); pt.x = e.clientX; pt.y = e.clientY; return pt.matrixTransform(svg.getScreenCTM().inverse()); }
  document.addEventListener('pointerdown', function (e) {
    var svg = e.target.closest && e.target.closest('#edMap');
    if (!svg) return;
    var size = e.target.getAttribute('data-ed-size'), g = e.target.closest('[data-ed]');
    if (!g) return;
    var id = g.getAttribute('data-ed'), p = edPos(id).slice(), start = svgPoint(svg, e);
    if (S.ed.sel !== id) { S.ed.sel = id; }
    S.ed.sel = id; S.ed.dragging = { id: id, mode: size ? 'size' : 'move', p: p, start: start, svg: svg, moved: false };
    e.preventDefault();
  });
  document.addEventListener('pointermove', function (e) {
    var d = S.ed && S.ed.dragging;
    if (!d) return;
    var pt = svgPoint(d.svg, e), dx = pt.x - d.start.x, dy = pt.y - d.start.y;
    if (Math.abs(dx) + Math.abs(dy) > 2) d.moved = true;
    var p = d.mode === 'move' ? [d.p[0] + dx, d.p[1] + dy, d.p[2], d.p[3]] : [d.p[0], d.p[1], Math.max(20, d.p[2] + dx), Math.max(20, d.p[3] + dy)];
    var g = d.svg.querySelector('[data-ed="' + CSS.escape(d.id) + '"]'), r = g.querySelector('rect'), t = g.querySelector('text'), h = g.querySelector('[data-ed-size]');
    r.setAttribute('x', p[0]); r.setAttribute('y', p[1]); r.setAttribute('width', p[2]); r.setAttribute('height', p[3]);
    t.setAttribute('x', p[0] + 6); t.setAttribute('y', p[1] + 18); h.setAttribute('x', p[0] + p[2] - 14); h.setAttribute('y', p[1] + p[3] - 14);
    d.now = p;
  });
  document.addEventListener('pointerup', function () {
    var d = S.ed && S.ed.dragging;
    if (!d) return;
    if (d.moved && d.now) S.ed.pos[d.id] = d.now;
    S.ed.dragging = null;
    render();
  });

  // ---------- dialogs, toast ----------
  // whoever opens a dialog with the keyboard is in it, not on the page behind it, and back where they were when it closes
  function behind(on) { [].forEach.call($('modal').parentElement.children, function (x) { if (x.id !== 'modal' && x.id !== 'toast') x.inert = on; }); }
  function modal(color, title, sub, body) {
    var m = $('modal');
    if (m.hidden) m.back = cwControl(document.activeElement);
    m.innerHTML = '<div class="dialog" role="dialog" aria-modal="true" aria-label="' + esc(title) + '"><div class="dialog-head ' + color + '"><h2>' + esc(title) + '</h2><span class="sub">' + esc(sub) + '</span></div><div class="dialog-body">' + body + '</div></div>';
    m.hidden = false;
    behind(true);
    var first = m.querySelector('input,select,textarea') || m.querySelector('button');
    if (first) first.focus();
  }
  function closeModal() {
    var m = $('modal'), back = !m.hidden && m.back;
    m.hidden = true; m.innerHTML = '';
    behind(false);
    if (!S.ov) { $('app').hidden = true; $('login').hidden = false; }
    back = back && document.querySelector(back);
    if (back) back.focus({ preventScroll: true });
  }
  // asked by the page itself: the browser's own box can be switched off, and then says "no" without a word
  // about: what follows from it, as the server says it; or, if typed, a text that somebody has written
  // S.seen goes with the answer: that a danger is over counts only for what was on the page when it was asked. A second fire may
  // be reported while the question stands there.
  function sure(title, text, about, yes, then, typed) {
    S.sure = then;
    S.seen = S.ov.dangerState || '';
    modal('red', title, text, '<div class="form">' + (about ? '<div class="' + (typed ? 'no-i18n' : 'srv') + '" dir="auto">' + esc(about) + '</div>' : '')
      + '<div class="dialog-foot"><button class="btn" data-act="close">Cancel</button><button class="btn-sos" data-act="sure">' + yes + '</button></div></div>');
  }
  // a visitor's report that no unit was sent for: the form with what the visitor wrote
  function visitorIncident(area, text) {
    var m = /another case: ([\s\S]*?)(?: - contact (.*))?$/.exec(text);
    reportDialog();
    $('rArea').value = area;
    if (m) { $('rDetails').value = m[1]; $('rContact').value = m[2] || ''; }
  }
  function reportDialog() {
    var v = S.venue;
    if (v.standIn) { toast('Not known: the server has not said it yet.', 'bad'); return; }   // which kinds of incidents there are; an SOS can be sent
    modal('blue', 'Report incident', 'It is sent to the nearest free unit with the right skills',
      '<form class="form" data-form="report"><label>What<select id="rCat" required><option value="">Choose what it is</option>' + v.categories.map(function (c) { return '<option value="' + esc(c.code) + '">' + esc(c.label + ' (' + c.priority + ')') + '</option>'; }).join('') + '</select></label>'
      + '<label>Where<select id="rArea" required>' + areaOptions('') + '</select></label><label>Details<textarea id="rDetails" maxlength="300" placeholder="What you see, who is involved"></textarea></label>'
      + '<div class="inline"><label>Contact<input id="rContact" placeholder="optional"></label><label>Language<input id="rLang" placeholder="optional"></label></div>'
      + '<div class="dialog-foot"><button type="button" class="btn" data-act="close">Cancel</button><button class="btn-primary">Report</button></div></form>');
  }
  // Whoever calls for help by radio must not be sent to themselves, and only a person knows who it was. Where the unit is, the server
  // knows as well, so the place may stay open then
  function callers(none) {
    return '<option value="">' + none + '</option>' + S.units.filter(function (u) { return u.status !== 'OFF_DUTY'; }).map(function (u) {
      return '<option value="' + esc(u.id) + '">' + esc(u.id + ' - ' + u.name + ' (' + u.area + ')') + '</option>';
    }).join('');
  }
  document.addEventListener('change', function (e) {
    var place = e.target.getAttribute && e.target.getAttribute('data-caller');
    if (place && $(place)) $(place).required = !e.target.value;
  });
  function callFor(unit, area, text, after) {
    // whoever has typed it in here knows of it
    var done = after;
    after = function (r) { var id = /^I(\d+) SOS at/.exec(r.message); if (id) S.ownCalls.push(+id[1]); done(r); };
    act('/api/sos', { area: area || null, unit: unit || null, radio: unit ? '1' : null, text: text || (unit ? '' : 'SOS from the control room') }, after);
  }
  function sosDialog() {
    modal('red', 'SOS', 'A CRITICAL incident: the nearest free units are sent at once',
      '<form class="form" data-form="sosd"><label>Who needs help<select id="dUnit" data-caller="dArea">' + callers('Somebody else, or not known') + '</select></label>'
      + '<label>Where<select id="dArea" required>' + areaOptions('') + '</select></label><label>What is happening<input id="dText" maxlength="300" placeholder="optional"></label>'
      + '<div class="dialog-foot"><button type="button" class="btn" data-act="close">Cancel</button><button class="btn-sos">Send SOS</button></div></form>');
  }
  // what was sent is not sent again by mistake: the next one starts with empty fields
  function empty() {
    [].forEach.call(arguments, function (id) { var x = $(id); if (x && x.type === 'checkbox') x.checked = false; else if (x) x.value = ''; });
  }
  // Every message stays for its own time, a refusal for longer: when the connection comes back, several answers arrive within
  // milliseconds, and the last one must not cover the others. Only "trying again" ('wait') goes as soon as there is an answer.
  function toast(text, kind) {
    var box = $('toast'), t = document.createElement('div');
    [].slice.call(box.children).forEach(function (x) { if (x.said === text || x.classList.contains('wait')) x.remove(); });
    if (box.children.length > 3) (box.querySelector('.good') || box.firstChild).remove();
    t.said = text; t.textContent = text; t.className = 'toast srv ' + (kind || '');
    box.appendChild(t);
    setTimeout(function () { t.remove(); }, kind === 'bad' ? 8000 : 4200);
  }

  // ---------- events ----------
  function go(arg) {
    var p = String(arg).split(':');
    if (p[0] === 'incident') { select(parseInt(p[1], 10)); return; }
    S.view = p[0]; store.set('view', S.view);
    if (p[0] === 'incidents') S.incFilter = p[1] || 'OPEN';
    if (p[0] === 'alerts' && S.alerts.length) { S.seenAlert = S.alerts[0].time; store.set('seenAlert', S.seenAlert); }
    if (p[0] === 'emergency' && (S.zone || S.ov.evacuation)) loadPreview().then(render);
    render(); window.scrollTo(0, 0);
  }
  document.addEventListener('click', function (e) {
    var el = e.target.closest('[data-act]');
    if (!el) { if (e.target === $('modal')) closeModal(); return; }
    var a = el.getAttribute('data-act'), arg = el.getAttribute('data-arg');
    switch (a) {
      case 'go': go(arg); break;
      case 'area': areaDialog(arg); break;
      case 'adj': var c = $('fCount'); c.value = Math.max(0, (parseInt(c.value, 10) || 0) + parseInt(arg, 10)); break;
      case 'close': closeModal(); break;
      case 'tscancel': api('/api/logout', {}).catch(function () { }); closeModal(); logout(); break;
      case 'inc': select(parseInt(arg, 10)); break;
      case 'unsel': S.sel = null; S.detail = null; render(); break;
      case 'incf': S.incFilter = arg; render(); break;
      case 'alf': S.alertFilter = arg; render(); break;
      case 'report': reportDialog(); break;
      case 'visitorinc': var vr = JSON.parse(arg); visitorIncident(vr[0], vr[1]); break;
      case 'sos': sosDialog(); break;
      case 'call': go('incidents'); select(parseInt(arg, 10)); break;
      case 'checkin': act('/api/checkin', {}); break;
      case 'auto': act('/api/automation', { on: el.checked ? '1' : '0' }); break;
      case 'review': act('/api/review', { id: S.sel, decision: arg, note: arg === 'true' ? 'approved in the web console' : 'rejected in the web console' }); break;
      case 'onscene': act('/api/onscene', { id: S.sel }); break;
      case 'escalate': act('/api/escalate', { id: S.sel }); break;
      case 'evacstart':
        modal('red', (S.ov.evacuation ? 'Extend the evacuation to ' : 'Start evacuation of ') + S.zone + '?', 'Every unit is told at once and public routes avoid the zone',
          '<div class="form"><div>Units inside the zone will guide people to their exit; every other unit keeps the exits clear. This is logged with your name.</div>'
          + (dangers().some(function (d) { return d.danger; }) ? '' : '<label>Where is the danger?<select id="evDanger"><option value="">not known yet: the ways out may lead through it</option>' + S.venue.areas.map(function (s) { return '<option>' + esc(s) + '</option>'; }).join('') + '</select></label>')
          + '<div class="dialog-foot"><button class="btn" data-act="close">Cancel</button><button class="btn-sos" data-act="evacgo">' + (S.ov.evacuation ? 'Extend the evacuation' : 'Start evacuation') + '</button></div></div>');
        break;
      // the preview's zone is part of the evacuation now, so the live plan is shown again
      case 'evacgo': var burns = $('evDanger') ? $('evDanger').value : ''; closeModal(); act('/api/evacuate', { zone: S.zone, danger: burns }, showLivePlan); break;
      // one press on the wrong button told every unit that the danger was over, and whoever waited before the fire to go in
      case 'evacend':
        var many = S.ov.evacuations.length > 1, one = many && S.ov.evacuations.filter(function (z) { return z.zone === arg; })[0];
        sure(one ? 'End the evacuation of ' + one.zone + ' only?' : 'End the evacuation of ' + S.ov.evacuation + '?',
          (one ? 'The evacuation of the other zones goes on.' : 'Every unit is told to resume normal duties.') + ' Only do this if you know that the danger is over.',
          one ? one.ifEnded : S.ov.ifEnded, 'End evacuation', function () { act('/api/evacuate/end', { zone: arg, seen: S.seen }, showLivePlan); });
        break;
      case 'theme': theme(); break;
      case 'logout': logout(); break;
      // the button stands at the top of every page: one press by mistake sent everybody out
      case 'propstart':
        var yes = proposals().filter(function (p) { return p.zone === arg; })[0];
        sure((S.ov.evacuation ? 'Extend the evacuation to ' : 'Start evacuation of ') + arg + '?', 'Every unit is told at once and public routes avoid the zone',
          yes && yes.reason, S.ov.evacuation ? 'Extend the evacuation' : 'Start evacuation', function () { act('/api/proposal', { decision: 'start', zone: arg }, showLivePlan); });
        break;
      case 'propdismiss':
        var no = proposals().filter(function (p) { return p.zone === arg; })[0];
        sure('Dismiss the proposal to evacuate ' + arg + '?', 'Only do this if you know that there is no danger.', no && no.ifDismissed, 'Dismiss',
          function () { act('/api/proposal', { decision: 'dismiss', zone: arg, seen: S.seen }); });
        break;
      case 'goon':
        modal('red', 'Go on without the other server?', 'This server can reach neither the witness nor the standby. It may be cut off from the network',
          '<div class="form"><div>Only do this if you know that the other server is not in charge, for example because it is switched off. If both take changes there are two versions of the venue. This is logged with your name.</div><div class="dialog-foot"><button class="btn" data-act="close">Cancel</button><button class="btn-sos" data-act="goonyes">Go on anyway</button></div></div>');
        break;
      case 'goonyes': closeModal(); act('/api/goon', {}); break;
      case 'unblock': var place = arg.split('|'), shut = S.ov.dangers.filter(function (d) { return d.area === place[0] && d.to === place[1]; })[0];
        sure('Open ' + place[0] + (place[1] ? ' - ' + place[1] : '') + ' again?', 'People and units are led through it again at once. Only do this if you know that it is safe.', shut && shut.ifOpened, 'Open it again', function () { act('/api/blocked/end', { area: place[0], to: place[1], seen: S.seen }); }); break;
      case 'goin': var why = S.detail.stopped;
        sure('Send ' + S.detail.unit + ' into ' + S.detail.area + '?', 'It goes in as soon as it reads this, although nobody is sent there otherwise.', why, 'Send it in', function () { act('/api/stopped', { id: arg, decision: 'go', seen: why }); }); break;
      case 'callback': act('/api/stopped', { id: arg, decision: 'back' }); break;
      case 'signok': act('/api/announcement', { id: arg, decision: 'approve' }); break;
      case 'signno': act('/api/announcement', { id: arg, decision: 'reject' }); break;
      case 'foundopen': foundDialog(parseInt(arg, 10)); break;
      case 'handover': handoverDialog(); break;
      case 'countreset': sure('Reset the count check?', 'Only do this after a full recount: the total now becomes the new starting point.', '', 'Reset', function () { act('/api/countcheck/reset', {}); }); break;
      case 'sure': var then = S.sure; closeModal(); then(); break;
      case 'plan': S.planMode = arg; store.set('planMode', arg); render(); break;
      case 'umsg': unitMessages(arg); break;
      case 'report-csv': download(reportUrl('csv'), 'crowdwatch-report.csv'); break;
      case 'report-print': openPage(reportUrl('html')); break;
      case 'qr': openPage('/api/qr'); break;
      case 'rp-play':
        if (S.rp.timer) { clearInterval(S.rp.timer); S.rp.timer = null; }
        else S.rp.timer = setInterval(function () { if (!S.rp || S.view !== 'replay' || S.rp.idx >= S.rp.frames.length - 1) { clearInterval(S.rp && S.rp.timer); if (S.rp) S.rp.timer = null; render(); return; } S.rp.idx++; render(); }, 400);
        render(); break;
      case 'pv-export': download('/api/privacy/export?find=' + encodeURIComponent(S.privacy.find), 'crowdwatch-personal-data.json'); break;
      case 'pv-erase':
        var ids = Array.prototype.map.call(document.querySelectorAll('.pv-id:checked'), function (c) { return c.value; });
        if (!ids.length) { toast('Select the incidents to erase first.', 'bad'); break; }
        sure('Erase the personal data of ' + ids.length + ' incident(s)?', 'This cannot be undone.', '', 'Erase', function () { act('/api/privacy/erase', { ids: ids.join(',') }, function () { S.privacy = null; }); });
        break;
      case 'pv-erase-text':
        var text = S.privacy.find;
        sure('Erase this text everywhere it stands?', 'This cannot be undone.', text, 'Erase', function () { act('/api/privacy/erase', { text: text }, function () { S.privacy = null; }); }, true);
        break;
      case 'ed-download':
        var blob = new Blob([editedVenueText()], { type: 'text/plain' }), a2 = document.createElement('a');
        a2.href = URL.createObjectURL(blob); a2.download = (S.venue && S.venue.code || 'venue') + '.venue'; document.body.appendChild(a2); a2.click(); a2.remove(); break;
      case 'ed-save': act('/api/venuefile', { text: editedVenueText() }); break;
      case 'auditcheck': api('/api/audit/check').then(function (r) { if (typeof r.intact === 'boolean') S.auditCheck = r; else toast(r.message, 'bad'); render(); }).catch(fail); break;
      case 'audit': api('/api/audit').then(function (r) { if (Array.isArray(r)) S.audit = r; else toast(r.message, 'bad'); render(); }).catch(fail); break;
      case 'twostep': api('/api/twostep/start', {}).then(function (r) { if (r.ok) S.twoStep = r; else toast(r.message, 'bad'); render(); }).catch(fail); break;
      case 'devrevoke': act('/api/devices/revoke', { unit: $('dcUnit').value }); break;
    }
  });
  document.addEventListener('input', function (e) {
    if (e.target.id === 'rpSlider' && S.rp) followSlider(parseInt(e.target.value, 10));
  });
  document.addEventListener('change', function (e) {
    if (e.target.id === 'eZone') { S.zone = e.target.value; S.preview = null; if (S.zone) loadPreview().then(render); else render(); }
    if (e.target.id === 'kArea') { empty('kTo'); render(); }   // its neighbours are others
  });
  document.addEventListener('submit', function (e) {
    var f = e.target.getAttribute('data-form');
    if (!f) return;
    e.preventDefault();
    var v = function (id) { var el = $(id); return el ? el.value.trim() : ''; };
    switch (f) {
      case 'count': act('/api/occupancy', { area: e.target.getAttribute('data-arg'), count: v('fCount'), source: 'STAFF' }, closeModal); break;
      case 'report': act('/api/incidents', { category: v('rCat'), area: v('rArea'), details: v('rDetails'), contact: v('rContact') || null, language: v('rLang') || null }, function () { closeModal(); }); break;
      case 'sosd': callFor(v('dUnit'), v('dArea'), v('dText'), function () { closeModal(); go('incidents'); }); break;
      case 'caller': act('/api/sos/caller', { id: S.sel, unit: v('bCaller') }); break;
      case 'sos': callFor(v('sUnit'), v('sArea'), v('sText'), function () { empty('sUnit', 'sArea', 'sText'); $('sArea').required = true; }); break;
      case 'preview': S.zone = v('eZone'); loadPreview().then(render).catch(fail); break;
      case 'broadcast': act('/api/broadcast', { text: v('bcText') }, function () { $('bcText').value = ''; }); break;
      case 'resolve': act('/api/resolve', { id: S.sel, note: v('bNote') }, function () { S.sel = null; S.detail = null; }); break;
      case 'reassign': act('/api/reassign', { id: S.sel, unit: v('bUnit'), reason: v('bReason') || 'reassigned in the web console' }); break;
      case 'alarm': act('/api/alarm', { area: v('aArea'), text: v('aText') }, function () { empty('aArea'); }); break;
      case 'block': act('/api/blocked', { area: v('kArea'), to: v('kTo'), why: v('kWhy'), danger: $('kDanger').checked ? '1' : '0' }, function () { empty('kArea', 'kTo', 'kWhy', 'kDanger'); render(); }); break;
      case 'announce': act('/api/announce', { text: v('anText') }, function () { $('anText').value = ''; }); break;
      case 'found': act('/api/found', { id: e.target.getAttribute('data-arg'), area: v('fdArea') }, closeModal); break;
      case 'foundperson': act('/api/foundperson', { area: v('fpArea'), details: v('fpDetails') }, function () { empty('fpArea', 'fpDetails'); }); break;
      case 'devcode': api('/api/devices/code', { unit: v('dcUnit') }).then(function (r) {
          if (!r.ok) { toast(r.message, 'bad'); return; }
          modal('blue', 'Scout device codes', r.unit, '<div class="form"><div>Type this code on the scout phone of ' + esc(r.unit) + '. It replaces the unit\'s earlier code.</div><div><span class="code-big">' + esc(r.code)
            + '</span></div><div class="dialog-foot"><button class="btn-primary" data-act="close">Close</button></div></div>');
        }).catch(fail); break;
      case 'twostepok': act('/api/twostep/confirm', { code: v('tsCode') }, function () { S.twoStep = null; loadMe().then(render); }); break;
      case 'twostepoff': act('/api/twostep/off', { code: v('tsOff') }, function () { loadMe().then(render); }); break;
      case 'user': act('/api/users', { name: v('uName'), role: v('uRole'), password: $('uPass').value || null, active: $('uActive').checked ? '1' : '0', twostep: $('uTsOff').checked ? 'off' : null, directory: $('uDir').checked ? '1' : null }, function () { $('uPass').value = ''; loadUsers().then(render); }); break;
      case 'imsg': act('/api/message', { unit: S.detail.unit, incident: S.sel, text: v('bMsg') }, function () { $('bMsg').value = ''; }); break;
      case 'umsg': act('/api/message', { unit: e.target.getAttribute('data-arg'), text: v('mText') }, function () { unitMessages(e.target.getAttribute('data-arg')); }); break;
      case 'weather': act('/api/weather', { temp: v('wT'), humidity: v('wH') }); break;
      case 'mypw': act('/api/password', { current: $('pwOld').value, password: $('pwNew').value }, function () { $('pwOld').value = ''; $('pwNew').value = ''; }); break;
      case 'ureset': api('/api/users/reset', { name: v('urName') }).then(function (r) {
          if (!r.ok) { toast(r.message, 'bad'); return; }
          modal('blue', 'Reset code', v('urName'), '<div class="form"><div>Give this code to ' + esc(v('urName')) + ' in person or by phone. On the sign-in page they choose "Forgot password?" and set a new password with it. It works once, for ' + r.minutes + ' minutes.</div><div><span class="code-big">' + esc(r.code) + '</span></div><div class="dialog-foot"><button class="btn-primary" data-act="close">Close</button></div></div>');
        }).catch(fail); break;
      case 'privacy': api('/api/privacy?find=' + encodeURIComponent(v('pvFind'))).then(function (r) { if (r.incidents) { S.privacy = r; render(); } else toast(r.message, 'bad'); }).catch(fail); break;
      case 'report-load': S.rep = { from: v('rpFrom'), to: v('rpTo') }; api(reportUrl('json')).then(function (r) { if (r.areas) { S.rep.data = r; render(); } else toast(r.message, 'bad'); }).catch(fail); break;
      case 'replay-load':
        if (S.rp && S.rp.timer) clearInterval(S.rp.timer);
        var f1 = v('rpS'), f2 = v('rpE');
        api('/api/replay?from=' + encodeURIComponent(f1 + ':00') + '&to=' + encodeURIComponent(f2 + ':00')).then(function (r) {
          if (!r.frames) { toast(r.message, 'bad'); return; }
          S.rp = { frames: r.frames, alerts: r.alerts.slice().reverse(), idx: 0, fromIn: f1, toIn: f2 }; render();
        }).catch(fail); break;
      case 'ed-pos': S.ed.pos[S.ed.sel] = [+v('edX'), +v('edY'), Math.max(10, +v('edW')), Math.max(10, +v('edH'))]; render(); break;
      case 'ed-add':
        var nid = v('edId').toUpperCase();
        if (S.venue.areas.indexOf(nid) >= 0 || S.ed.added.some(function (a) { return a.id === nid; })) { toast('There is already an area ' + nid + '.', 'bad'); break; }
        S.ed.added.push({ id: nid, name: v('edName'), sector: v('edSector'), type: v('edType') || 'HALL', capacity: v('edCap'), size: v('edSize') });
        S.ed.pos[nid] = [S.layout.w / 2 - 80, S.layout.h / 2 - 50, 160, 100]; S.ed.sel = nid; render(); break;
      case 'tssetup':
        api('/api/twostep/confirm', { code: v('tsSetCode') }).then(function (r) { toast(r.message, r.ok ? 'good' : 'bad'); if (r.ok) { closeModal(); welcome(); } }).catch(fail); break;
      case 'pwreset':
        cwFetch('/api/password/reset', { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded' }, body: new URLSearchParams({ user: v('rsUser'), code: v('rsCode'), password: $('rsPass').value }).toString() })
          .then(function (r) { return r.json(); }).then(function (r) { toast(r.message, r.ok ? 'good' : 'bad'); if (r.ok) closeModal(); }).catch(fail); break;
      case 'lostreport': act('/api/incidents', { category: lostCategory(), area: v('lArea'), details: v('lDetails'), contact: v('lContact') || null, language: v('lLang') || null },
        function () { empty('lArea', 'lDetails', 'lContact', 'lLang'); }); break;
    }
  });
  document.addEventListener('keydown', function (e) {
    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') { e.preventDefault(); $('search').focus(); $('search').select(); }
    if (e.key === 'Escape') { if (!$('modal').hidden) closeModal(); else if (S.sel != null) { S.sel = null; render(); } }
  });
  $('search').addEventListener('keydown', function (e) {
    if (e.key !== 'Enter') return;
    var q = this.value.trim(), u = q.toUpperCase();
    if (!q) return;
    var m = /^I?(\d+)$/i.exec(q);
    if (m) { select(parseInt(m[1], 10)); return; }
    var a = S.areas.filter(function (x) { return x.id.toUpperCase() === u; })[0] || S.areas.filter(function (x) { return (x.id + ' ' + x.name).toUpperCase().indexOf(u) >= 0; })[0];
    if (a) { areaDialog(a.id); return; }
    var un = S.units.filter(function (x) { return (x.id + ' ' + x.name).toUpperCase().indexOf(u) >= 0; })[0];
    if (un) { go('units'); toast(un.id + ' - ' + un.name + ': ' + un.status + ' at ' + un.area + (un.task ? ', on I' + un.task.id : ''), 'good'); return; }
    toast('Nothing called "' + q + '".', 'bad');
  });
  $('themeBtn').onclick = theme;
  $('soundBtn').onclick = function () {
    if (audio && audio.state === 'running') { store.set('mute', muted() ? '0' : '1'); ring(true); }
    soundLabel();
  };
  $('bellBtn').onclick = function () { go('alerts'); };
  new ResizeObserver(function (e) { document.documentElement.style.setProperty('--topH', e[0].target.offsetHeight + 'px'); placeBlade(); }).observe(document.querySelector('.top'));
  $('officerBtn').onclick = function () { act('/api/checkin', {}); };
  $('logoutBtn').onclick = function () { logout(); };

  function theme(set) {
    var light = typeof set === 'string' ? set === 'light' : !document.body.classList.contains('light');
    document.body.classList.toggle('light', light);
    document.body.classList.toggle('dark', !light);
    $('themeLabel').textContent = light ? 'Dark' : 'Light';
    store.set('theme', light ? 'light' : 'dark');
    if (S.ov) render();
  }

  // ---------- sign in ----------
  // officers check in on signing in; operators do not supervise
  function welcome() {
    (can('OFFICER') ? api('/api/checkin', {}) : Promise.resolve({ ok: true, message: 'Signed in as ' + S.officer + ' (' + S.role + ')' })).then(function (c) { start(); toast(c.message, c.ok ? 'good' : 'bad'); });
  }
  // the role needs two-step sign-in, and nothing else works until it is set up
  function twoStepSetUp() {
    api('/api/twostep/start', {}).then(function (r) {
      if (!r.ok) { logout(r.message); return; }
      $('app').hidden = false; $('login').hidden = true;
      modal('blue', 'Set up two-step sign-in', 'Your role needs a code from an authenticator app as well as the password',
        '<div class="sub">Add CrowdWatch to an authenticator app (Google Authenticator, Microsoft Authenticator, Aegis ...) with this key, or open the link on the phone, then enter the code the app shows.</div>'
        + '<div><span class="code-big">' + esc(r.secret.replace(/(.{4})/g, '$1 ').trim()) + '</span></div><div class="sub"><a href="' + esc(r.link) + '">Open in the authenticator app</a></div>'
        + '<form class="form" data-form="tssetup"><label>Code from the app<input id="tsSetCode" inputmode="numeric" maxlength="6" required></label>'
        + '<div class="dialog-foot"><button type="button" class="btn" data-act="tscancel">Sign out</button><button class="btn-primary">Switch on</button></div></form>');
    }).catch(function (err) { logout(err.message); });
  }
  // ---------- nobody has touched the console for a while ----------
  // Its session has ended, and nobody can read or change anything here without signing in. But it stands in a control room:
  // it goes on saying, and sounding, that there is an SOS, and where.
  var CALLS = ['SOS', 'ALARM'], WORDS = { SOS: 'SOS', PROPOSAL: 'EVACUATION PROPOSED', EVACUATION: 'EVACUATION' };
  function lock() {
    S.locked = S.token; S.token = ''; S.calls = 0;
    signInPage('');
    $('lgUser').value = S.officer;
    S.timer = setInterval(watch, POLL_MS); watch();
  }
  function watch() {
    var token = S.locked;
    if (S.watching) return;
    S.watching = true;
    cwFetch('/api/watch', { headers: { Authorization: 'Bearer ' + token } }, 8).then(function (r) {
      if (S.locked !== token) return;   // signed in or out meanwhile
      if (r.status === 401) { ring(false); logout('This console was signed out. It does not show or sound an SOS any more.'); return; }
      return r.json().then(function (w) {
        var fresh = urgentSince(w.alerts), now = performance.now();
        if (fresh.length) ring(true);
        if (fresh.some(function (a) { return CALLS.indexOf(a.kind) >= 0; })) S.calls = now;
        // an SOS sounds again and again until somebody touches the console: whoever should hear it may be in the next room
        else if (S.calls && now - S.calls > 15000 && w.open.some(function (o) { return o.kind === 'SOS'; })) { ring(true); S.calls = now; }
        showWatch(w.open.map(function (o) { return '<div class="now">' + WORDS[o.kind] + ': <span class="no-i18n">' + esc(o.where) + '</span> <span class="sub no-i18n" style="color:inherit">' + esc(o.since) + '</span></div>'; }).join('')
          + '<div class="calm">Nobody has used this console for a while. Sign in to go on. An SOS is still shown and sounded here.</div>');
        document.title = w.open.length ? '(!) ' + T(WORDS[w.open[0].kind]) + ' - CrowdWatch' : 'CrowdWatch - ' + w.venue;
      });
    }).catch(function () { showWatch('<div class="now">The server is not answering: an SOS would not be shown here.</div>'); }).then(function () { S.watching = false; });
  }
  function showWatch(html) {
    if (!S.locked) return;
    $('lgWatch').hidden = false;
    cwPut($('lgWatch'), html);
  }
  ['pointerdown', 'keydown'].forEach(function (t) { document.addEventListener(t, function () { S.calls = 0; }, { capture: true, passive: true }); });
  // signed in again, or signed out: the old session ends for good
  function unlock() {
    clearInterval(S.timer);
    if (!S.locked) return;
    cwFetch('/api/logout', { method: 'POST', headers: { Authorization: 'Bearer ' + S.locked } }).catch(function () { });
    S.locked = ''; S.calls = 0;
    $('lgWatch').hidden = true;
    document.title = 'CrowdWatch console';
  }
  function start() {
    unlock();
    LOOK.begin();
    $('login').hidden = true; $('app').hidden = false;
    poll();
    Promise.all([loadUsers(), loadMe()]).then(render);
    clearInterval(S.timer); S.timer = setInterval(poll, POLL_MS); // also behind another window: an SOS must be heard there
  }
  // shows user name and password when the server has personal logins, otherwise officer name and control key
  function loginMode(user) {
    S.userMode = user;
    $('lgUserBox').hidden = !user; $('lgKeyBox').hidden = user;
    $('lgSwitch').hidden = !S.logins;
    $('lgSwitch').textContent = user ? 'Use the control key instead' : 'Use my user name and password';
    $('lgSubmit').textContent = user ? 'Sign in' : 'Sign in and check in';
    (user ? $('lgUser') : $('lgOfficer')).focus();
  }
  function logout(msg) {
    if (S.token) cwFetch('/api/logout', { method: 'POST', headers: auth() }).catch(function () { });
    unlock();
    S.key = ''; S.token = '';
    store.set('key', null); store.set('token', null); store.set('role', null);
    signInPage(typeof msg === 'string' ? msg : '');
  }
  function signInPage(msg) {
    clearInterval(S.timer);
    closeModal();
    S.role = ''; S.users = null; S.audit = null; S.auditCheck = null; S.privacy = null;
    $('app').hidden = true; $('login').hidden = false;
    $('lgErr').textContent = msg;
    $('lgOfficer').value = S.officer;
    cwFetch('/api/me', null, 8).then(function (r) { return r.json(); }).then(function (me) { S.logins = !!me.logins; loginMode(S.logins); }).catch(unknownMode);
  }
  // which way of signing in the server wants is not known: then there is a choice, and the one this browser used before comes first
  function unknownMode() {
    S.logins = true;
    var begun = ['lgUser', 'lgPass', 'lgOfficer', 'lgKey'].some(function (id) { return $(id).value; });
    loginMode(begun ? S.userMode : !S.key);
  }
  $('lgSwitch').addEventListener('click', function () { loginMode(!S.userMode); });
  $('lgForgot').addEventListener('click', function () {
    $('app').hidden = false; $('login').hidden = true;
    modal('blue', 'Forgot password?', 'Ask an administrator for a reset code first',
      '<form class="form" data-form="pwreset"><label>User name<input id="rsUser" required autocapitalize="none" value="' + esc($('lgUser').value) + '"></label><label>Reset code<input id="rsCode" required autocapitalize="characters"></label>'
      + '<label>New password (at least 8 characters)<input id="rsPass" type="password" minlength="8" required autocomplete="new-password"></label>'
      + '<div class="dialog-foot"><button type="button" class="btn" data-act="close">Cancel</button><button class="btn-primary">Set the new password</button></div></form>');
  });
  $('loginForm').addEventListener('submit', function (e) {
    e.preventDefault();
    $('lgErr').textContent = '';
    if (S.userMode) {
      var body = new URLSearchParams({ user: $('lgUser').value.trim(), password: $('lgPass').value });
      if (!$('lgCodeBox').hidden) body.append('code', $('lgCode').value.trim());
      cwFetch('/api/login', { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded' }, body: body.toString() }, 20).then(function (r) { return r.json(); }).then(function (r) {
        if (r.needCode) { $('lgCodeBox').hidden = false; $('lgCode').value = ''; $('lgCode').focus(); }
        if (!r.ok) { $('lgErr').textContent = r.message; return; }
        $('lgPass').value = ''; $('lgCode').value = ''; $('lgCodeBox').hidden = true;
        S.token = r.token; S.role = r.role; S.officer = r.name; S.key = '';
        store.set('token', S.token); store.set('role', S.role); store.set('officer', S.officer); store.set('key', null);
        if (r.twoStepSetUp) twoStepSetUp(); else welcome();
      }).catch(function (err) { $('lgErr').textContent = err.message || 'The server cannot be reached.'; });
      return;
    }
    S.officer = $('lgOfficer').value.trim(); S.key = $('lgKey').value.trim(); S.token = '';
    if (!S.officer) { $('lgErr').textContent = 'Officer name'; return; }
    api('/api/checkin', { officer: S.officer }).then(function (r) {
      if (!r.ok) { $('lgErr').textContent = r.message; return; }
      store.set('key', S.key); store.set('officer', S.officer); store.set('token', null);
      start(); toast(r.message, 'good');
    }).catch(function (err) { $('lgErr').textContent = err.message || 'The server cannot be reached.'; });
  });

  // redraw in the new language (long generated sentences are written per language)
  document.addEventListener('cwlang', function () { if (S.ov && !$('app').hidden) render(); });
  theme(store.get('theme') || 'dark');
  $('lgPlain').hidden = !window.cwPlain;
  function begin() {
    var token = S.token, key = S.key;
    cwFetch('/api/me', { headers: auth() }, 8).then(function (r) { if (r.status >= 500) throw new Error(); return r.json(); }).then(function (me) {
      if (token !== S.token || key !== S.key || !$('app').hidden) return;   // somebody has signed in while this was under way
      S.logins = !!me.logins; $('lgErr').textContent = '';
      if (me.signedIn && (S.token || S.officer)) {
        if (S.token) { S.role = me.role; S.officer = me.name; }
        if (me.twoStepSetUp) twoStepSetUp(); else start();
      } else if (S.token) lock(); else logout();
    }).catch(function () {
      if (token !== S.token || key !== S.key || !$('app').hidden) return;
      // whoever is signed in stays so. If only this one request fails, everything else is shown; otherwise the page says that nothing comes
      if (S.token || S.key) { start(); return; }
      if (S.logins === null) unknownMode();
      $('lgErr').textContent = 'The server cannot be reached. Trying again...';
      setTimeout(begin, 3000);
    });
  }
  begin();
  // without its colours and its hidden parts the page is no use either
  window.cwReady = !!(window.cwT && window.cwServer && cssVar('CRITICAL'));
})();
