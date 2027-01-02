/* The page on a scout's phone: one hand, sun, noise, a bad connection and no time. So SOS and the answers to a task are always
   on the screen. What the control room sends is heard, and stands at the top until somebody has read it; if it cannot be heard,
   the page says so. What is pressed without a connection waits and is sent later. And every question is asked by the page. */
const $ = id => document.getElementById(id);
const T = text => (window.cwT ? cwT(text) : text);
const esc = text => String(text == null ? '' : text).replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));
const clock = time => new Date(time).toTimeString().substring(0, 5);
const show = (id, on) => { $(id).hidden = !on; };
// only when it changes: Safari sends no click for a button whose text was renewed while it was being pressed
const write = (id, text) => { const e = $(id); if (e.written !== text) e.textContent = e.written = text; };
const say = (text, ok, about) => cwSay($('out'), text, ok, about);

// what the phone remembers; a browser that keeps nothing (a private window) remembers it while the page is open
const memory = {};
function stored(name) {
  if (name in memory) return memory[name];
  try { return localStorage.getItem(name) || ''; } catch (e) { return ''; }
}
function store(name, value) {
  memory[name] = value;
  try { localStorage.setItem(name, value); } catch (e) { /* kept nowhere, or too large with a photo */ }
}

let unit = stored('cwUnit'), key = stored('cwKey');
let latest = null; // what the server said last
let now = null;    // the same as it is on the page: a button is about what is shown, not about what comes while it is pressed
let task = null;   // the task the buttons are about: always the one that is shown

function start() {
  const typed = $('uid').value.trim().toUpperCase();
  if (!typed) { $('uid').focus(); return; }
  if (typed !== stored('cwLast')) { store('cwSeen', ''); store('cwRead', ''); }   // the messages of another unit
  unit = typed;
  store('cwUnit', unit);
  store('cwLast', unit);
  if ($('key')) { key = $('key').value; store('cwKey', key); }
  begin();
}

function begin() {
  show('setup', false);
  show('main', true);
  $('who').textContent = 'Unit ' + unit;
  poll();
  setInterval(poll, 3000);
  setInterval(connection, 1000);
  send();
  stayAwake();
  ears();
}

// ---- being heard ----
// Browsers let a page sound, and shake the phone, only after somebody has touched it. A page that was loaded again has not been
// touched, however long the scout has been using it: a task came without a sound. Until it can be heard the page says so.
let audio = null;
function ears() {
  const Audio = window.AudioContext || window.webkitAudioContext;
  try { audio = audio || new Audio(); } catch (e) { return; }
  audio.onstatechange = soundNotice;
  soundNotice();
}
function soundNotice() { show('sound', audio && audio.state !== 'running'); }
['pointerup', 'touchend', 'click', 'keydown'].forEach(touch => document.addEventListener(touch, () => {
  if (audio && audio.state !== 'running') audio.resume().catch(() => {});
}, true));

// three long tones for an order, a short one for news
function alarm(news) {
  try { if (navigator.vibrate) navigator.vibrate(news ? [200] : [400, 150, 400, 150, 400]); } catch (e) { /* cannot */ }
  if (!audio || audio.state !== 'running') return;
  playback(true);   // or an iPhone that is switched to silent stays silent
  (news ? [0] : [0, 0.55, 1.1]).forEach(after => tone(audio.currentTime + after, news ? 0.2 : 0.4));
  setTimeout(playback, 2000, false);
}
function tone(at, seconds) {
  const sound = audio.createOscillator();
  sound.type = 'square';
  sound.frequency.value = 880;
  sound.connect(audio.destination);
  sound.start(at);
  sound.stop(at + seconds);
}
function playback(on) {
  try { if (navigator.audioSession) navigator.audioSession.type = on ? 'playback' : 'auto'; } catch (e) { /* not known here */ }
}

// A phone that sleeps hears no order. The screen stays on where the browser allows it, only over HTTPS; else the page says it.
let sleepy = false;
async function stayAwake() {
  try {
    const lock = await navigator.wakeLock.request('screen');
    sleepy = false;
    lock.addEventListener('release', () => { if (!document.hidden) sleepy = true; });
  } catch (e) { sleepy = true; }
}
document.addEventListener('visibilitychange', () => {
  if (document.hidden || !unit) return;
  stayAwake();
  if (audio && audio.state !== 'running') audio.resume().catch(() => {});
  poll();
});

// ---- the connection ----
let polling = false, lastOk = Date.now(), okAt = performance.now(), warned = false, standby = '';
async function poll() {
  if (polling || !unit) return;
  polling = true;
  try {
    const query = '/api/unit?id=' + encodeURIComponent(unit) + (battery >= 0 ? '&battery=' + battery : '');
    const reply = await cwFetch(query, { headers: { 'X-Api-Key': key } }, 8);
    if (reply.status >= 500) throw Object.assign(new Error(), { lost: true });   // no order reaches this phone in that way either
    lastOk = Date.now();
    okAt = performance.now();
    warned = false;
    if (waiting.length) send();
    if (reply.status === 401 || reply.status === 403) { trouble('Key not accepted: tap Change unit and enter the scout key.'); return; }
    const u = await reply.json();
    standby = u.standby || standby;
    trouble(u.ok ? '' : u.message);
    if (u.ok) { latest = u; cwDraw(draw); loadMap(); }
  } catch (e) {
    if (!e.lost) trouble(e.message);
  } finally {
    polling = false;
    connection();
  }
}
function trouble(text) {
  write('troubleText', text);
  show('trouble', text);
}
// Said clearly, and heard: without a connection no order reaches this phone. By two clocks: one can be set back, the other
// stops while the phone sleeps.
function connection() {
  const seconds = Math.max(Date.now() - lastOk, performance.now() - okAt) / 1000;
  show('net', seconds > 10);
  if (seconds > 10) write('net', 'NO CONNECTION since ' + clock(lastOk) + '. New orders do not reach this phone: listen to the radio.');
  show('other', seconds > 20 && /^https?:\/\//.test(standby));
  if (seconds > 20 && !warned) { warned = true; alarm(); }
  cwSay($('out'));   // answers that have been there long enough go
  sosButton();
  attention();
}

// ---- the page ----
function draw() {
  const u = now = latest;
  task = u.task;
  if (!hereChosen) $('here').value = u.area;
  $('who').textContent = u.id + ' - ' + u.name;
  $('state').textContent = T(u.status) + ' @ ' + u.area;
  drawEvacuation(u);
  drawBlocked(u);
  drawNews(u);
  drawTask(u);
  drawMap(u);
  drawLookouts(u);
  $('msgs').innerHTML = u.messages.map(line).join('');
  ring(u);
  attention();
}
document.addEventListener('cwlang', () => { if (latest) cwDraw(draw); keep(); });   // another language: at once, not with the next answer
// a message. Its kind stands in front only where the text does not say itself what to do: "HOLD" before "OPEN AGAIN", "LOOKOUT" before
// "STAND DOWN" or "CANCELLED" before "STOP: do not go there" would say the opposite (the same rule as in UnitMessage)
const saysItself = m => m.kind === 'EVACUATE' || !/^(MESSAGE|BROADCAST)$/.test(m.kind) && /^[A-Z]{2}/.test(m.text);
const line = m => '<div class="' + m.kind + '"><b>' + m.time.substring(11, 16) + (saysItself(m) ? '' : ' ' + T(m.kind))
  + '</b> <span class="srv" dir="auto">' + esc(m.text) + '</span></div>';

// as long as the evacuation lasts, with what this unit has to do in it; or as long as the unit is in a dangerous place
function drawEvacuation(u) {
  show('evac', u.evacuation || u.leave);
  $('evac').className = u.leave ? 'leave' : '';
  const order = u.evacuation ? u.order : u.leave;
  cwPut($('evac'), u.evacuation || u.leave
    ? '<div>' + (u.evacuation ? 'EVACUATION IN PROGRESS: ' + esc(u.evacuation) : 'DANGER WHERE YOU ARE') + '</div>'
      + (order ? '<div class="srv" dir="auto">' + esc(order) + '</div>' : '')
      + (u.leave ? '<button data-act="out">I am out</button>' : '') + (toLeave(u) ? '<button data-act="read-leave">Seen</button>' : '')
    : '');
}
// a unit that is in a dangerous place, and has not pressed yet that it has read it: the time of the order then, or ''
const GET_OUT = /^GET OUT /;
function toLeave(u) {
  const order = u.leave && u.messages.find(m => GET_OUT.test(m.text));
  return order && mark(order) !== stored('cwLeave') ? mark(order) : '';
}
function readLeave() {
  store('cwLeave', toLeave(now));
  draw();
}

// where nobody is led through: visitors ask a scout for the way. In an evacuation the order says it
const danger = d => d.area + (d.to ? ' - ' + d.to : '') + ' (' + d.why + ')';
function drawBlocked(u) {
  show('blocked', u.dangers.length && !u.order);
  $('blocked').innerHTML = '<div>' + T('Lead nobody through:') + ' <b class="no-i18n" dir="auto">' + u.dangers.map(d => esc(danger(d))).join(', ') + '</b></div>';
}

function drawTask(u) {
  const box = $('task'), t = u.task;
  box.className = (t ? t.priority + (t.acknowledged ? '' : ' new') + (t.stop ? ' stop' : '') : 'none') + (u.call ? ' called' : '');
  $('ack').classList.toggle('due', !!t && !t.acknowledged);
  show('foundTask', u.lostTask);
  // whoever called for help sees at the top whether somebody comes
  const call = u.call ? '<div class="call srv" dir="auto">' + esc(u.call) + '</div>' : '';
  // whoever found somebody goes on seeing where to bring them, also after "Seen"
  const brings = u.brings ? '<div class="go srv" dir="auto">' + esc(u.brings) + '</div>' : '';
  if (!t) { cwPut(box, call + brings || standBy(u)); return; }
  const typed = /^Automatic: /.test(t.details) ? 'srv' : 'no-i18n';
  // before a fire: no way in, but why not, and who decides
  const stop = t.stop ? '<div class="halt"><b>' + T('STOP before') + ' <span class="no-i18n">' + esc(t.area) + '</span></b><br><span class="srv" dir="auto">' + esc(t.stop) + '</span><br>'
    + T('Do not go in. Tell the control room what you see: it decides whether you go in.') + '</div>' : '';
  // and then that they go on. "You may go in now" only where it is not dangerous any more: whoever is inside goes on with the task as well
  const go = t.go, title = go && '<b>' + T(go) + ' <span class="no-i18n">' + esc(t.area) + '</span></b><br>', sure = go === 'GO IN:' || go && !t.warning;
  const goes = sure ? '<div class="go">' + title + T(go === 'GO IN:' ? 'The control room has decided that you go in.' : 'The STOP is over: you may go in now.') + '</div>' : '';
  const warning = t.warning && !t.stop ? '<div class="halt">' + (sure ? '' : title) + '<span class="srv" dir="auto">' + esc(t.warning) + '</span></div>' : '';
  const found = t.found ? '<div class="go srv" dir="auto">' + esc(t.found) + '</div>' : '';
  cwPut(box, call + stop + goes + warning + brings + found + '<b>' + (t.category === 'SOS' ? T('SOS') + ' ' : '') + 'I' + t.id + ' ' + T(t.priority) + '</b><br>' + esc(t.label)
    + '<br>' + T('Where') + ': <b>' + esc(t.area) + '</b> ' + esc(t.areaName)
    + (t.stop ? '' : '<br>' + T('Route:') + ' ' + esc(T(t.route)))
    + (t.details ? '<br>' + T('Details:') + ' <span class="' + typed + '" dir="auto">' + esc(t.details) + '</span>' : '')
    + '<br>' + T('Status:') + ' ' + T(t.status) + (t.acknowledged ? ' ' + T('(acknowledged)') : ' - <b>' + T('PLEASE ACKNOWLEDGE') + '</b>'));
}
// without a task: why none will come, if none will
function standBy(u) {
  if (u.status === 'OFF_DUTY') return '<div>You are off duty and get no tasks.</div><button data-act="duty-on">Start duty</button>';
  if (u.status === 'UNREACHABLE') return '<div>You did not answer, so you get no tasks.</div><button data-act="ack">I am here again</button>';
  return '<div>No task. Stand by.</div>' + (sleepy ? '<div>Keep the screen of this phone on: asleep, it hears no orders.</div>' : '');
}

function drawLookouts(u) {
  cwPut($('look'), u.lookouts.filter(l => !task || l.id !== task.id).map(l =>
    '<div><b>LOOKOUT I' + l.id + '</b> (missing ' + l.minutes + ' min, last seen ' + esc(l.area) + ')<br><span class="no-i18n" dir="auto">' + esc(l.details) + '</span>'
    + '<button class="found" data-act="found" data-id="' + l.id + '">Found - I am with them</button></div>').join(''));
}

// ---- what the control room sends ----
const ORDER = /^(TASK|REMINDER|CANCELLED|SOS|SOS_NEARBY|EVACUATE|LOOKOUT|HOLD|MOVE|CHECK|BACKUP)$/;
const closedHere = new Set();   // incidents closed on this phone: nobody has to be told that they are closed
// a message is known by its time and kind; its text changes when personal data is erased from it
const mark = m => m.time + ' ' + m.kind;
function since(messages, known) {
  const at = messages.findIndex(m => mark(m) === known);
  return at < 0 ? messages : messages.slice(0, at);
}

// everything that is new is heard, an order longer than news, and also when a note came right after it
let lastStop = 0;
function ring(u) {
  // somebody walks towards a fire, or is in it: that is heard again and again until they have answered
  if (!(task && task.stop && !task.acknowledged) && !toLeave(u)) lastStop = 0;
  else if (!lastStop) lastStop = performance.now();
  else if (performance.now() - lastStop > 10000) { lastStop = performance.now(); alarm(); }
  const seen = stored('cwSeen'), newest = u.messages.length ? mark(u.messages[0]) : 'none';
  if (newest === seen) return;
  store('cwSeen', newest);
  if (!seen) {   // the first look of this phone: only what is still open
    if (u.order || u.leave || task && !task.acknowledged) alarm();
    return;
  }
  const fresh = since(u.messages, seen).filter(m => !closedHere.has(m.incident));
  if (fresh.some(m => ORDER.test(m.kind))) alarm();
  else if (fresh.length) alarm(true);
}

// what nobody has read yet, the newest first, until "Seen" is pressed
function drawNews(u) {
  const unread = since(u.messages, stored('cwRead')).filter(m => !isElsewhere(m, u)), more = unread.length - 3;
  show('news', unread.length);
  cwPut($('news'), unread.length ? unread.slice(0, 3).map(line).join('') + (more > 0 ? '<div>and ' + more + ' more under Messages</div>' : '')
    + '<button data-act="read">Seen</button>' : '');
}
// what the page says in another place, and what is over. That the way, the priority or the meeting point has changed is news, and
// that somebody has been found
const IN_BOX = /^(REMINDER - not acknowledged: )?((GO ON: |GO IN: )?(TASK|SOS) I\d|STOP before )/;
function isElsewhere(m, u) {
  return /^(TASK|REMINDER|SOS)$/.test(m.kind) && IN_BOX.test(m.text)           // the task has its own box
    || m.kind === 'EVACUATE' && (!u.order || !/ GOES ON\.$/.test(m.text))      // and so has what to do in an evacuation: now, not before
    || GET_OUT.test(m.text)                                                    // or in a dangerous place
    || m.kind === 'LOOKOUT' && /^LOOKOUT/.test(m.text) && !u.lookouts.some(l => l.id === m.incident)      // found meanwhile
    || closedHere.has(m.incident);
}
function read() {
  if (now.messages.length) store('cwRead', mark(now.messages[0]));
  draw();
}

// what is new stands at the top; whoever has scrolled away from it is told, and led to it
let missed = '';
function attention() {
  const top = belowHeader(), bottom = $('bar').getBoundingClientRect().top;
  const away = id => { const box = $(id).getBoundingClientRect(); return box.height > 0 && (box.bottom < top + 30 || box.top > bottom - 30); };
  missed = away('evac') ? 'evac' : task && !task.acknowledged && away('task') ? 'task' : away('news') ? 'news' : '';
  if (missed) write('unread', { evac: now.evacuation ? 'EVACUATION: tap to read' : 'DANGER: tap to read', task: 'NEW TASK: tap to read', news: 'NEW MESSAGE: tap to read' }[missed]);
  $('unread').className = missed === 'evac' ? 'danger' : '';
  show('unread', missed);
}
const belowHeader = () => document.querySelector('header').getBoundingClientRect().bottom;
function goToMissed() {
  if (missed) scrollBy({ top: $(missed).getBoundingClientRect().top - belowHeader() - 8, behavior: 'smooth' });
}
document.addEventListener('scroll', attention, { passive: true });
// what the browser scrolls to, such as the field somebody begins to write in, is not left under the header or the bar
if (window.ResizeObserver) {
  const header = document.querySelector('header'), room = new ResizeObserver(() => {
    const above = getComputedStyle(header).position === 'sticky' ? header.offsetHeight : 0;
    document.documentElement.style.scrollPadding = above + 8 + 'px 0 ' + ($('bar').offsetHeight + 8) + 'px';
  });
  room.observe(header);
  room.observe($('bar'));
}

// ---- questions ----
// Asked by the page itself. The browser's own boxes (confirm, prompt) can be switched off, by the person or by the app that
// shows the page: then they say "no" by themselves, and an SOS was not sent, without a word.
let answer = null, closing = null;
function ask(question) {
  if (answer) answer(null);
  $('askText').textContent = question.text;
  $('askFields').innerHTML = (question.fields || []).join('');
  $('askYes').textContent = question.yes;
  $('askYes').className = question.red ? 'red' : '';
  $('askNo').textContent = question.no || 'Cancel';
  show('ask', true);
  behind(true);
  // the "back" of an Android phone means no; without this it leaves the page
  if (window.CloseWatcher && !closing) { closing = new CloseWatcher(); closing.onclose = () => { closing = null; answered(false); }; }
  ($('askFields').querySelector(':required') || $('askYes')).focus();
  return new Promise(done => { answer = done; });
}
const field = (id, label, more) => '<label>' + label + '<input id="' + id + '" maxlength="300" enterkeyhint="send" autocomplete="off" ' + (more || '') + '></label>';
function answered(yes) {
  const done = answer, values = {};
  $('askFields').querySelectorAll('input, select').forEach(f => { values[f.id] = f.value.trim(); });
  answer = null;
  if (closing) { closing.destroy(); closing = null; }
  show('ask', false);
  behind(false);
  if (done) done(yes ? values : null);
}
function behind(on) { [document.querySelector('header'), $('main')].forEach(part => { part.inert = on; }); }
$('askForm').addEventListener('submit', e => { e.preventDefault(); answered(true); });
document.addEventListener('keydown', e => { if (e.key === 'Escape' && answer) answered(false); });

// An iPhone lays its keyboard over the page (Android makes the page smaller): what is always in sight at the bottom moves up.
function aboveKeyboard() {
  const v = window.visualViewport, typing = /^(INPUT|TEXTAREA)$/.test(document.activeElement.tagName);
  const covered = typing && v.scale < 1.05 ? innerHeight - v.height - v.offsetTop : 0;
  document.documentElement.style.setProperty('--under', (covered > 80 ? Math.round(covered) : 0) + 'px');
}
if (window.visualViewport) ['resize', 'scroll'].forEach(what => visualViewport.addEventListener(what, aboveKeyboard));

// ---- SOS ----
let sosPressed = -1e9, sosSent = -1e9, sosRefused = -1e9;   // by performance.now()
async function sos() {
  if (performance.now() - sosPressed < 3000) return;   // hammered on: it is on its way
  const areas = layout ? layout.places.concat(layout.staffOnly) : [], here = now ? now.area : '';
  const place = a => '<option' + (a === here ? ' selected' : '') + '>' + esc(a) + '</option>';
  const where = areas.includes(here) ? '<label>Where are you?<select id="sosArea">' + areas.map(place).join('') + '</select></label>' : '';
  const said = await ask({ text: 'Send SOS from your position?', fields: [where, field('sosText', 'What is happening? (optional)')], yes: 'SEND SOS', red: true });
  if (!said) return;
  sosPressed = performance.now();
  const data = { unit, text: said.sosText };
  if (said.sosArea && said.sosArea !== here) data.area = said.sosArea;   // else the server knows it, and better
  post('/api/sos', data, 'SOS');
}
// the button itself says what has become of it
function sosButton() {
  const mine = waiting.find(o => o.path === '/api/sos'), sent = performance.now() - sosSent < 10000, refused = performance.now() - sosRefused < 30000;
  write('sos', mine ? (mine.tried ? 'SOS NOT SENT YET' : 'SENDING SOS...') : sent ? 'SOS SENT' : refused ? 'SOS REFUSED: USE THE RADIO' : 'SOS');
  $('sos').className = !mine && sent ? 'sent' : '';
}

// ---- what is sent from here ----
// It waits in this list until the server has answered it: an SOS pressed without a connection must not be lost. The list is kept
// in the browser, so it survives a reload, and every entry has a number, so that the server does it once although it may arrive
// twice.
let waiting = [];
try { waiting = JSON.parse(stored('cwWaiting') || '[]'); } catch (e) { /* not ours */ }
function keep() {
  store('cwWaiting', JSON.stringify(waiting));
  const late = waiting.filter(o => o.tried);
  show('wait', late.length);
  write('waitText', late.length
    ? 'NOT SENT YET: ' + late.map(o => T(o.what) + ' ' + clock(o.at)).join(', ') + '. It is sent as soon as there is a connection. IF IT IS URGENT USE THE RADIO.'
    : '');
  sosButton();
}
function post(path, data, what) {
  if (path === '/api/position' || path === '/api/duty') waiting = waiting.filter(o => o.path !== path || !o.tried);   // the newest one counts
  const again = waiting.some(o => o.path === path && JSON.stringify(o.data) === JSON.stringify(data));
  if (again) return send();   // pressed again while it waits: it is one wish
  const o = { once: cwOnce(), path, data, what, at: Date.now() };
  o.tried = waiting.some(x => x.tried && lane(x) === lane(o));   // behind one that cannot be sent: neither is this one, and the page says so
  waiting.push(o);
  keep();
  return send();
}
// three lanes, so that an SOS never waits behind a photo that a bad connection holds up; each in the order it was pressed
const lane = o => (o.path === '/api/sos' ? 0 : o.data.photo ? 2 : 1), busy = [false, false, false];
function send() { return Promise.all([0, 1, 2].map(sendLane)).then(() => { if (!waiting.length) poll(); }); }
async function sendLane(n) {
  if (busy[n]) return;
  busy[n] = true;
  try {
    for (let o; (o = waiting.find(x => lane(x) === n));) {
      const began = performance.now(), reply = outOfDate(o) ? { over: true } : await sendOne(o), took = performance.now() - began;
      if (!reply) {
        // the server gives a request 5 seconds. If the others get their answers but the photo does not, the connection is too slow
        // for it: a smaller picture gets through
        if (o.data.photo && took > 3000 && performance.now() - okAt < 9000)
          o.data.photo = await shrink(o.data.photo, long => Math.max(320, long / 2)).catch(() => o.data.photo);
        waiting.forEach(x => { if (lane(x) === n) x.tried = true; });
        keep();
        break;
      }
      waiting = waiting.filter(x => x !== o);
      if (n === 0) { if (reply.ok) sosSent = performance.now(); else sosRefused = performance.now(); }
      keep();
      if (!reply.over) say(reply.message, reply.ok, o.tried ? T(o.what) + ' ' + clock(o.at) : '');
    }
  } finally {
    busy[n] = false;
  }
}
// the unit may be elsewhere by now; or the other server has had this one for a while
const outOfDate = o => o.path === '/api/position' && Date.now() - o.at > 600000 || o.handed && Date.now() - o.handed > 300000;
// the server's answer, or null if it did not get there, or nobody knows whether it did
async function sendOne(o) {
  const body = new URLSearchParams(o.data);
  if (Date.now() - o.at > 60000 && body.has('text')) body.set('text', (body.get('text').substring(0, 280) + ' (' + clock(o.at) + ')').trim());   // when it was written
  body.set('once', o.once);
  if (key) body.set('key', key);
  try {
    const reply = await cwFetch(o.path, { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded' }, body }, o.data.photo ? 12 : 10);
    if (reply.status >= 500 || reply.status === 429) return null;
    return await reply.json().catch(() => ({ message: 'HTTP ' + reply.status }));
  } catch (e) { return null; }
}

// ---- the other buttons ----
function forTask(path, what) {
  if (!task) { say('No task.'); return; }
  post(path, { id: task.id }, what);
}
// Whoever waits in front of a fire has not arrived: the control room would believe that somebody is with the person inside
async function onScene() {
  if (!task || !task.stop) { forTask('/api/onscene', 'On scene'); return; }
  const { id, area } = task;
  if (await ask({ text: T('You were told to stop. Are you INSIDE?') + ' ' + area, yes: 'I am inside', red: true })) post('/api/onscene', { id, inside: 1 }, 'On scene');
}
async function resolve() {
  if (!task) { say('No task.'); return; }
  const id = task.id, said = await ask({ text: 'I' + id + ' - ' + T('Resolved') + '?', fields: [field('note', 'Closing note (optional)')], yes: 'Resolved' });
  if (!said) return;
  closedHere.add(id);
  post('/api/resolve', { id, note: said.note }, 'Resolved');
}
async function found(id) {
  const said = await ask({ text: 'I' + id + ' - ' + T('Person FOUND (I am with them)') + '? ' + T('Stay with the person.'), yes: 'Person found' });
  if (said) post('/api/found', { id, unit }, 'Person found');
}
async function foundPerson() {
  const said = await ask({
    text: 'I found someone who is lost',
    fields: [field('person', 'Describe the person you found (age, clothes, language)', 'required'), field('contact', 'Their contact or companion (optional)')],
    yes: 'Send',
  });
  if (said) post('/api/foundperson', { unit, area: '', details: said.person, contact: said.contact }, 'Person found');
}
// one touch in the wrong place must not take back an SOS
async function drop() {
  const late = waiting.filter(o => o.tried);
  if (!late.length || !await ask({ text: T('Do not send it') + '? ' + late.map(o => T(o.what) + ' ' + clock(o.at)).join(', '), yes: 'Do not send it' })) return;
  waiting = waiting.filter(o => !late.includes(o));
  keep();
}
let hereChosen = false;   // until then the box shows where the control room believes the unit is
$('here').addEventListener('change', () => { hereChosen = true; });
function imHere() {
  if (!$('here').value) { say('Choose where you are.'); return; }   // the unit is in a staff-only area, which is not in the list
  hereChosen = false;
  post('/api/position', { unit, area: $('here').value }, 'I am here');
}
// out of a dangerous place, and where: or somebody goes in to look for this unit
async function out() {
  const burns = now.dangers.filter(d => d.danger && !d.to).map(d => d.area), places = layout ? layout.places.filter(a => !burns.includes(a)) : [];
  const where = places.length
    ? '<label>Where are you now?<select id="outAt" required><option value="">Choose the place</option>' + places.map(a => '<option>' + esc(a) + '</option>').join('') + '</select></label>'
    : field('outAt', 'Where are you now?', 'required');
  const said = await ask({ text: 'You are out of the dangerous place?', fields: [where], yes: 'I am out' });
  if (said) post('/api/position', { unit, area: said.outAt }, 'I am out');
}
async function endDuty() {
  if (await ask({ text: 'End your duty now?', yes: 'End duty' })) post('/api/duty', { unit, on: 0 }, 'End duty');
}
async function sendMessage() {
  const text = $('mtext').value.trim(), photo = $('mphoto').files[0], data = { unit, text, from: 'unit' };
  if (!text && !photo) { say('Write a message or add a photo.'); return; }
  if (task) data.incident = task.id;
  try { if (photo) data.photo = await shrink(URL.createObjectURL(photo), () => 1600); } catch (e) { say('The photo could not be read.', false); return; }
  $('mtext').value = '';
  $('mphoto').value = '';
  post('/api/message', data, 'Message');
}
// a photo as a picture that is small enough; most: how long its longer side may be, from how long it is
function shrink(source, most) {
  return new Promise((done, failed) => {
    const image = new Image();
    image.onload = () => {
      const long = Math.max(image.width, image.height), scale = Math.min(1, most(long) / long), canvas = document.createElement('canvas');
      canvas.width = Math.round(image.width * scale);
      canvas.height = Math.round(image.height * scale);
      canvas.getContext('2d').drawImage(image, 0, 0, canvas.width, canvas.height);
      done(canvas.toDataURL('image/jpeg', 0.8));
    };
    image.onerror = failed;
    image.src = source;
  });
}
function changeUnit() {
  store('cwUnit', '');
  location.reload();
}

let battery = -1;
if (navigator.getBattery) navigator.getBattery().then(b => {
  const level = () => { battery = Math.round(b.level * 100); };
  level();
  b.addEventListener('levelchange', level);
}).catch(() => {});

// ---- the venue ----
// Its places and its drawing, once there is a connection: the page may have been opened without one. Orders do not wait for it.
let layout = null, mapUrl = null, loading = false, drawingAsked = -1e9;
async function loadMap() {
  if (layout && !layout.places.concat(layout.staffOnly).includes(now.area)) { layout = mapUrl = null; drawingAsked = -1e9; }   // another venue
  if (loading || layout && (mapUrl || !layout.image || performance.now() - drawingAsked < 60000)) return;
  loading = true;
  const headers = { 'X-Api-Key': key };
  try {
    if (!layout) {
      const reply = await (await cwFetch('/api/layout', { headers }, 8)).json();
      if (!reply.places) return;
      layout = reply;
      $('here').innerHTML = layout.places.map(id => '<option>' + esc(id) + '</option>').join('');
      cwDraw(draw);
    }
    if (!layout.image) return;
    drawingAsked = performance.now();
    const image = await cwFetch('/api/map', { headers }, 20);
    if (image.ok) mapUrl = URL.createObjectURL(await image.blob());
    cwDraw(draw);
  } catch (e) { /* no connection: tried again after the next answer of the server */
  } finally { loading = false; }
}
// the unit, its task and the route between them
function drawMap(u) {
  show('map', layout && layout.map && u.task);
  if ($('map').hidden) return;
  const stops = /^\[(.*)\]/.exec(u.task.route || ''), way = stops ? stops[1].split(' -> ') : [];   // no line where there is no way
  const middle = {}, shown = layout.areas.filter(a => way.concat(u.area, u.task.area).includes(a.id));
  layout.areas.forEach(a => { middle[a.id] = [a.x + a.w / 2, a.y + a.h / 2]; });
  let left = 0, top = 0, right = layout.w, bottom = layout.h;
  if (shown.length) {
    left = Math.min(...shown.map(a => a.x));
    top = Math.min(...shown.map(a => a.y));
    right = Math.max(...shown.map(a => a.x + a.w));
    bottom = Math.max(...shown.map(a => a.y + a.h));
  }
  const edge = Math.max(120, (right - left) * 0.25);
  left = Math.max(0, left - edge);
  top = Math.max(0, top - edge);
  right = Math.min(layout.w, right + edge);
  bottom = Math.min(layout.h, bottom + edge);
  const areas = layout.areas.map(a => {
    const goal = a.id === u.task.area, me = a.id === u.area, colour = goal ? '#ff4d5e' : me ? '#4c9bff' : '#3a4a66';
    const shape = a.shape ? '<polygon points="' + a.shape.join(' ') + '"' : '<rect x="' + a.x + '" y="' + a.y + '" width="' + a.w + '" height="' + a.h + '" rx="8"';
    return shape + ' fill="' + (goal || me ? colour : '#ffffff') + '" fill-opacity="' + (goal || me ? 0.45 : 0.06) + '" stroke="' + colour + '" stroke-width="' + (goal || me ? 5 : 1) + '"/>'
      + (goal || me ? '<text x="' + (a.x + 8) + '" y="' + (a.y + 28) + '" font-size="26" font-weight="700" fill="#fff">' + T(goal ? 'TASK' : 'YOU') + ' ' + esc(a.id) + '</text>' : '');
  }).join('');
  const points = way.map(id => middle[id]).filter(Boolean);
  const route = points.length < 2 ? '' : '<polyline points="' + points.map(p => p.join(',')).join(' ')
    + '" fill="none" stroke="#ffd166" stroke-width="10" stroke-linecap="round" stroke-linejoin="round" stroke-dasharray="22 14"/>';
  const signs = u.dangers.map(d => {
    const a = middle[d.area], b = d.to ? middle[d.to] : a;
    return a && b ? noEntry((a[0] + b[0]) / 2, (a[1] + b[1]) / 2) : '';
  }).join('');
  const drawing = '<svg viewBox="' + [left, top, right - left, bottom - top].join(' ') + '">'
    + (mapUrl ? '<image href="' + mapUrl + '" width="' + layout.w + '" height="' + layout.h + '"/>' : '') + areas + route + signs + '</svg>';
  if (drawing !== drawn) $('map').innerHTML = drawn = drawing;   // not every 3 seconds: it flickers, and costs battery
}
let drawn = '';
const noEntry = (x, y) => '<g class="no-way"><circle cx="' + x + '" cy="' + y + '" r="26" fill="#e11d48" stroke="#fff" stroke-width="3"/><rect x="' + (x - 16) + '" y="' + (y - 4) + '" width="32" height="8" fill="#fff"/></g>';

// ---- to the standby server and back ----
// The server may be gone and the standby in charge: goes on there as the same unit, with what is not sent yet. The part of an
// address after # stays in the browser, no server sees it.
function other() {
  waiting.forEach(o => { o.handed = Date.now(); });
  keep();
  const more = waiting.map(o => ({ ...o, handed: undefined, data: { ...o.data, photo: undefined } }));
  location.href = standby + '/scout#' + encodeURIComponent(JSON.stringify({ unit, key, waiting: more }));
}
// Anybody can write such a link. So only what a scout can press is taken from it; and where no key proves that it comes from
// this phone, or the phone knows another unit or key, the person is asked first.
const PRESSED = ['/api/sos', '/api/ack', '/api/onscene', '/api/resolve', '/api/message', '/api/position', '/api/duty', '/api/found', '/api/foundperson'];
async function arrive() {
  if (location.hash.length < 2) return;
  let link;
  try { link = JSON.parse(decodeURIComponent(location.hash.substring(1))); } catch (e) { return; }
  history.replaceState(null, '', '/scout');
  const theirs = String(link.unit || ''), theirKey = String(link.key || '');
  const more = (Array.isArray(link.waiting) ? link.waiting : []).filter(o => o && PRESSED.includes(o.path) && !waiting.some(x => x.once === o.once))
    .map(o => ({ once: String(o.once), path: o.path, data: { ...o.data }, what: String(o.what), at: Number(o.at) }));
  if (!theirs) return;
  if (unit && (unit !== theirs || key !== theirKey)
    && !await ask({ text: T('This link is for another unit or key. Go on with it?') + ' ' + theirs, yes: 'Go on as ' + theirs, no: 'Stay as ' + unit })) return;
  unit = theirs;
  key = theirKey;
  store('cwUnit', unit);
  store('cwLast', unit);
  store('cwKey', key);
  if (more.length && (key || await ask({ text: T('Not sent yet. Send it now?') + ' ' + more.map(o => T(o.what) + ' ' + clock(o.at)).join(', '), yes: 'Send', no: 'Do not send it' })))
    waiting.push(...more);
  keep();
}

const ACTIONS = {
  start,
  sos,
  // with what is on the screen: the press may arrive late, when there is another order that nobody has read
  ack: () => post('/api/ack', { unit, read: task ? task.sign : '' }, 'Acknowledge'),
  onscene: onScene,
  resolve,
  read,
  'read-leave': readLeave,
  unread: goToMissed,
  sound: () => {},   // any touch gives the page its sound
  found: button => found(Number(button.dataset.id)),
  'found-task': () => { if (task) found(task.id); },
  'found-person': foundPerson,
  send: sendMessage,
  here: imHere,
  out,
  'duty-on': () => post('/api/duty', { unit, on: 1 }, 'Start duty'),
  'duty-off': endDuty,
  drop,
  other,
  'change-unit': changeUnit,
  'ask-no': () => answered(false),
};
document.addEventListener('click', e => {
  const button = e.target.closest('[data-act]');
  if (button && ACTIONS[button.dataset.act]) ACTIONS[button.dataset.act](button);
});

// Kept on the phone, so that the page opens, and SOS can be pressed, without a connection. Browsers allow that only over HTTPS.
if (navigator.serviceWorker) navigator.serviceWorker.register('/scout-offline.js', { scope: '/scout' }).catch(() => {});

$('setup').addEventListener('keydown', e => { if (e.key === 'Enter' && e.target.tagName === 'INPUT') start(); });
$('uid').value = stored('cwLast');
if ($('key')) $('key').value = key;
arrive().then(() => { if (unit) begin(); });
window.cwReady = !!(window.cwFetch && window.cwT && window.cwServer);
