// End-to-end test: two simulated phones join a room, share location, relay audio, sync music.
process.env.PORT = process.env.PORT || '18080';
const assert = require('assert');
const WebSocket = require('ws');
const { server } = require('./server');

const BASE = `http://127.0.0.1:${process.env.PORT}`;
const WS = `ws://127.0.0.1:${process.env.PORT}/ws`;

function client(id, name) {
  const ws = new WebSocket(WS);
  const inbox = [];
  const waiters = [];
  ws.on('message', (data, isBinary) => {
    const msg = isBinary ? { t: 'audio', data } : JSON.parse(data.toString());
    inbox.push(msg);
    for (const w of [...waiters]) if (w.pred(msg)) { waiters.splice(waiters.indexOf(w), 1); w.resolve(msg); }
  });
  const wait = (pred, ms = 2000) => new Promise((resolve, reject) => {
    const hit = inbox.find(pred);
    if (hit) { inbox.splice(inbox.indexOf(hit), 1); return resolve(hit); }
    const w = { pred, resolve };
    waiters.push(w);
    setTimeout(() => reject(new Error(`${name}: timeout waiting`)), ms);
  });
  const open = new Promise((r) => ws.on('open', r));
  return { ws, wait, open, send: (o) => ws.send(JSON.stringify(o)), id, name };
}

(async () => {
  await new Promise((r) => server.listening ? r() : server.on('listening', r));
  const a = client('phone-a', 'Jaswanth');
  const b = client('phone-b', 'Ravi');
  await Promise.all([a.open, b.open]);

  a.send({ t: 'join', room: 'trip1', id: a.id, name: a.name });
  const wa = await a.wait((m) => m.t === 'welcome');
  assert.strictEqual(wa.room, 'TRIP1');
  assert.strictEqual(wa.members.length, 0);

  b.send({ t: 'join', room: 'TRIP1', id: b.id, name: b.name, caps: ['stream'] });
  const wb = await b.wait((m) => m.t === 'welcome');
  assert.deepStrictEqual(wb.members.map((m) => m.name), ['Jaswanth']);
  const joined = await a.wait((m) => m.t === 'member' && m.m.id === b.id);
  assert.strictEqual(joined.m.name, 'Ravi');
  console.log('ok join');

  // clock sync
  a.send({ t: 'ping', c: 123 });
  const pong = await a.wait((m) => m.t === 'pong');
  assert.strictEqual(pong.c, 123);
  assert.ok(pong.s > 0);
  console.log('ok ping');

  // location + speed
  a.send({ t: 'loc', lat: 17.385, lng: 78.4867, speed: 72.5, heading: 90, acc: 5 });
  const loc = await b.wait((m) => m.t === 'member' && m.m.id === a.id && m.m.lat !== null);
  assert.strictEqual(loc.m.speed, 72.5);
  console.log('ok location', loc.m.lat, loc.m.lng, loc.m.speed + ' km/h');

  // audio relay: binary frame prefixed with sender id
  const payload = Buffer.from([1, 2, 3, 4, 5, 6]);
  b.ws.send(payload);
  const au = await a.wait((m) => m.t === 'audio');
  const n = au.data[0];
  assert.strictEqual(au.data.slice(1, 1 + n).toString(), b.id);
  assert.deepStrictEqual([...au.data.slice(1 + n)], [...payload]);
  console.log('ok audio relay');

  // music upload + sync
  const song = Buffer.alloc(200000, 7);
  const up = await fetch(`${BASE}/upload?room=TRIP1`, { method: 'POST', body: song, headers: { 'Content-Type': 'application/octet-stream' } });
  assert.strictEqual(up.status, 200);
  const { trackId } = await up.json();
  a.send({ t: 'music', a: 'load', trackId, title: 'Road Song' });
  const m1 = await b.wait((m) => m.t === 'music' && m.s && m.s.trackId === trackId);
  assert.strictEqual(m1.s.playing, false);
  const dl = await fetch(BASE + m1.s.url);
  assert.strictEqual(Buffer.from(await dl.arrayBuffer()).length, song.length);
  const part = await fetch(BASE + m1.s.url, { headers: { Range: 'bytes=10-19' } });
  assert.strictEqual(part.status, 206);
  assert.strictEqual(Buffer.from(await part.arrayBuffer()).length, 10);
  assert.strictEqual(m1.s.djId, a.id);
  b.send({ t: 'music', a: 'stop' }); // not the DJ: must be ignored
  a.send({ t: 'music', a: 'play', pos: 5000 });
  const m2 = await b.wait((m) => m.t === 'music' && (!m.s || m.s.playing));
  assert.ok(m2.s, 'non-DJ stop was not ignored');
  assert.strictEqual(m2.s.pos, 5000);
  assert.ok(m2.s.at > Date.now(), 'play should be scheduled in the future');
  console.log('ok music sync (only the DJ controls it)');

  // chat was removed: a chat message must not be relayed
  b.send({ t: 'chat', text: 'Chai stop at next dhaba?' });
  await assert.rejects(a.wait((m) => m.t === 'chat', 300), /timeout/, 'chat should be gone');
  console.log('ok no chat');

  // reconnect with same id replaces old socket, keeps location
  const a2 = client('phone-a', 'Jaswanth');
  await a2.open;
  a2.send({ t: 'join', room: 'TRIP1', id: a.id, name: a.name, caps: ['stream'] });
  const wa2 = await a2.wait((m) => m.t === 'welcome');
  assert.strictEqual(wa2.music.trackId, trackId);
  await new Promise((r) => a.ws.on('close', r));
  console.log('ok reconnect');

  // streaming link: only real music-app links, then everyone gets a link card
  a2.send({ t: 'music', a: 'link', url: 'https://evil.example.com/x' }); // ignored
  a2.send({ t: 'music', a: 'link', url: 'https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT' });
  const ln = await b.wait((m) => m.t === 'music' && m.s && m.s.kind === 'link');
  assert.strictEqual(ln.s.url, 'https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT');
  assert.strictEqual(ln.s.djId, a.id);
  console.log('ok music link');

  // live stream: only the streaming DJ's music frames are relayed, voice still flows
  const tune = Buffer.concat([Buffer.from('CVM1'), Buffer.from([9, 9, 9])]);
  b.ws.send(tune); // b is not the DJ: dropped
  a2.send({ t: 'music', a: 'stream' });
  const st = await b.wait((m) => m.t === 'music' && m.s && m.s.kind === 'stream');
  assert.strictEqual(st.s.djId, a.id);
  a2.ws.send(tune);
  const got = await b.wait((m) => m.t === 'audio');
  assert.deepStrictEqual([...got.data.slice(1 + got.data[0])], [...tune]);
  await assert.rejects(a2.wait((m) => m.t === 'audio', 300), /timeout/, 'non-DJ music frame was relayed');
  // second session after stop must work too (reported: only the first stream was heard)
  a2.send({ t: 'music', a: 'stop' });
  await b.wait((m) => m.t === 'music' && m.s === null);
  a2.send({ t: 'music', a: 'stream' });
  await b.wait((m) => m.t === 'music' && m.s && m.s.kind === 'stream');
  a2.ws.send(tune);
  await b.wait((m) => m.t === 'audio');
  console.log('ok live stream relay (twice)');

  // shared destination: broadcast, and given to late joiners in welcome
  a2.send({ t: 'dest', name: 'Murthal dhaba', lat: 29.03, lng: 77.07 });
  const de = await b.wait((m) => m.t === 'dest');
  assert.strictEqual(de.d.name, 'Murthal dhaba');
  assert.strictEqual(de.d.by, 'Jaswanth');
  const late = client('phone-c', 'Kiran');
  await late.open;
  late.send({ t: 'join', room: 'TRIP1', id: late.id, name: late.name });
  const wl = await late.wait((m) => m.t === 'welcome');
  assert.strictEqual(wl.dest.lat, 29.03);
  late.ws.close();
  console.log('ok shared destination');

  // leave
  b.ws.close();
  const left = await a2.wait((m) => m.t === 'left' && m.id === b.id);
  assert.ok(left);
  console.log('ok leave');

  console.log('ALL TESTS PASSED');
  process.exit(0);
})().catch((e) => { console.error('TEST FAILED', e); process.exit(1); });
