// node test.js
const assert = require('assert');
const { isDue } = require('./server');

const wed730 = new Date(2026, 11, 2, 7, 30); // Wednesday
const a = { enabled: true, time: '07:30', days: [], lastFired: null };
assert(isDue(a, wed730), 'one-time alarm fires at its minute');
assert(!isDue({ ...a, time: '07:31' }, wed730), 'wrong minute');
assert(!isDue({ ...a, enabled: false }, wed730), 'disabled');
assert(isDue({ ...a, days: [3] }, wed730), 'Wednesday repeat');
assert(!isDue({ ...a, days: [1, 2] }, wed730), 'not a Mon/Tue day');
assert(!isDue({ ...a, lastFired: wed730.toISOString().slice(0, 16) }, wed730), 'no double fire in same minute');
console.log('ok');
