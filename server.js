// Family alarm server. Zero dependencies: `node server.js`.
// First run: `node server.js setpass <family-password>`
const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const DATA = path.join(__dirname, 'data.json');
const PORT = process.env.PORT || 8080;
const SOUNDS = path.join(__dirname, 'sounds');
const TYPES = { '.mp3': 'audio/mpeg', '.ogg': 'audio/ogg', '.wav': 'audio/wav', '.m4a': 'audio/mp4' };
const listSounds = () => (fs.existsSync(SOUNDS) ? fs.readdirSync(SOUNDS).filter((f) => TYPES[path.extname(f).toLowerCase()]) : []);

const load = () => (fs.existsSync(DATA) ? JSON.parse(fs.readFileSync(DATA, 'utf8')) : { members: [], alarms: [], tokens: [] });
const save = () => fs.writeFileSync(DATA, JSON.stringify(db, null, 2));
let db = load();

const hash = (pw, salt) => crypto.scryptSync(String(pw), salt, 32).toString('hex');
function checkPassword(pw) {
  if (!db.passHash || typeof pw !== 'string') return false;
  return crypto.timingSafeEqual(Buffer.from(hash(pw, db.salt), 'hex'), Buffer.from(db.passHash, 'hex'));
}

// An alarm is due if enabled, the clock matches HH:MM, today is one of its days (none = one-time),
// and it hasn't already fired this minute.
const minuteKey = (d) => d.toISOString().slice(0, 16);
function isDue(a, now) {
  const hhmm = String(now.getHours()).padStart(2, '0') + ':' + String(now.getMinutes()).padStart(2, '0');
  return a.enabled && a.time === hhmm && (!a.days.length || a.days.includes(now.getDay())) && a.lastFired !== minuteKey(now);
}

function tick(now = new Date()) {
  let changed = false;
  for (const a of db.alarms) {
    if (!isDue(a, now)) continue;
    a.ringing = true;
    a.lastFired = minuteKey(now);
    if (!a.days.length) a.enabled = false; // one-time alarm
    changed = true;
  }
  if (changed) save();
}

const send = (res, code, obj) => { res.writeHead(code, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(obj)); };
const readBody = (req) => new Promise((ok, fail) => {
  let s = '';
  req.on('data', (c) => { s += c; if (s.length > 10000) { req.destroy(); fail(new Error('too big')); } });
  req.on('end', () => { try { ok(s ? JSON.parse(s) : {}); } catch (e) { fail(e); } });
});
const slowFail = (res) => setTimeout(() => send(res, 401, { error: 'Wrong password' }), 1000); // slows guessing

async function handle(req, res) {
  const url = new URL(req.url, 'http://x');
  if (req.method === 'GET' && url.pathname === '/') {
    res.writeHead(200, { 'Content-Type': 'text/html' });
    return fs.createReadStream(path.join(__dirname, 'index.html')).pipe(res);
  }
  if (req.method === 'GET' && url.pathname.startsWith('/sounds/')) {
    const name = decodeURIComponent(url.pathname.slice(8));
    if (!listSounds().includes(name)) return send(res, 404, { error: 'No such sound' }); // also blocks ../ tricks
    res.writeHead(200, { 'Content-Type': TYPES[path.extname(name).toLowerCase()] });
    return fs.createReadStream(path.join(SOUNDS, name)).pipe(res);
  }
  const body = req.method === 'POST' ? await readBody(req) : {};

  if (url.pathname === '/api/login' && req.method === 'POST') {
    if (!checkPassword(body.password)) return slowFail(res);
    const token = crypto.randomBytes(24).toString('hex');
    db.tokens.push(token); save();
    return send(res, 200, { token });
  }

  // Stopping a ringing alarm always needs the password typed again, from any device (no login needed).
  if (url.pathname === '/api/dismiss' && req.method === 'POST') {
    if (!checkPassword(body.password)) return slowFail(res);
    const a = db.alarms.find((x) => x.id === body.id);
    if (a) { a.ringing = false; a.lastFired = minuteKey(new Date()); save(); } // lastFired: don't re-ring this minute
    return send(res, 200, {});
  }

  if (!db.tokens.includes(req.headers['x-token'])) return send(res, 401, { error: 'Log in' });
  const ringing = (pred) => db.alarms.some((a) => a.ringing && pred(a));

  if (url.pathname === '/api/state' && req.method === 'GET') return send(res, 200, { members: db.members, alarms: db.alarms, sounds: listSounds() });

  if (url.pathname === '/api/members' && req.method === 'POST') {
    const name = String(body.name || '').trim().slice(0, 40);
    if (!name) return send(res, 400, { error: 'Name required' });
    if (body.remove) {
      if (ringing((a) => a.member === name)) return send(res, 400, { error: 'Stop their alarm with the password first' });
      db.members = db.members.filter((m) => m !== name);
      db.alarms = db.alarms.filter((a) => a.member !== name);
    } else if (!db.members.includes(name)) db.members.push(name);
    save(); return send(res, 200, {});
  }

  if (url.pathname === '/api/alarms' && req.method === 'POST') {
    const { member, time, label } = body;
    const days = Array.isArray(body.days) ? body.days.map(Number).filter((d) => d >= 0 && d <= 6) : [];
    if (!db.members.includes(member) || !/^([01]\d|2[0-3]):[0-5]\d$/.test(time)) return send(res, 400, { error: 'Bad member or time' });
    const sound = listSounds().includes(body.sound) ? body.sound : ''; // '' = built-in siren
    db.alarms.push({ id: crypto.randomUUID(), member, time, days, sound, label: String(label || '').slice(0, 60), enabled: true, ringing: false, lastFired: null });
    save(); return send(res, 200, {});
  }

  // Deleting must not become a password-free way to silence a ringing alarm.
  if (url.pathname === '/api/alarms/delete' && req.method === 'POST') {
    if (ringing((a) => a.id === body.id)) return send(res, 400, { error: 'Stop it with the password first' });
    db.alarms = db.alarms.filter((a) => a.id !== body.id);
    save(); return send(res, 200, {});
  }

  send(res, 404, { error: 'Not found' });
}

if (require.main === module) {
  if (process.argv[2] === 'setpass') {
    if (!process.argv[3]) { console.error('Usage: node server.js setpass <password>'); process.exit(1); }
    db.salt = crypto.randomBytes(16).toString('hex');
    db.passHash = hash(process.argv[3], db.salt);
    db.tokens = []; // log every device out
    save(); console.log('Family password set.'); process.exit(0);
  }
  if (!db.passHash) { console.error('Set a password first: node server.js setpass <password>'); process.exit(1); }
  setInterval(tick, 5000);
  http.createServer((req, res) => handle(req, res).catch(() => send(res, 400, { error: 'Bad request' })))
    .listen(PORT, () => console.log(`Alarm server on http://localhost:${PORT}`));
}

module.exports = { isDue };
