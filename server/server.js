// Convoy relay server
// - WebSocket /ws : rooms, member locations, push-to-talk audio relay, music sync, chat, clock sync
// - POST /upload?room=CODE : upload a song (raw body), returns { trackId }
// - GET  /track/:id        : download a song (supports Range)
// - GET  /health           : health check

const http = require('http');
const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const { WebSocketServer } = require('ws');

const PORT = Number(process.env.PORT) || 8080;
const TRACK_DIR = process.env.TRACK_DIR || path.join(os.tmpdir(), 'convoy-tracks');
const MAX_TRACK_BYTES = 40 * 1024 * 1024; // 40 MB per song
const ROOM_TTL_MS = 30 * 60 * 1000; // keep an empty room (and its songs) for 30 min
const ROOM_RE = /^[A-Z0-9]{3,12}$/;

fs.mkdirSync(TRACK_DIR, { recursive: true });

/** rooms: code -> { members: Map<id, {ws, info}>, music: object|null, tracks: Set<string>, emptySince: number|null } */
const rooms = new Map();

function getRoom(code) {
  let room = rooms.get(code);
  if (!room) {
    room = { members: new Map(), music: null, tracks: new Set(), emptySince: Date.now() };
    rooms.set(code, room);
  }
  return room;
}

function send(ws, obj) {
  if (ws.readyState === ws.OPEN) ws.send(JSON.stringify(obj));
}

function broadcast(room, obj, exceptId) {
  const data = JSON.stringify(obj);
  for (const [id, m] of room.members) {
    if (id !== exceptId && m.ws.readyState === m.ws.OPEN) m.ws.send(data);
  }
}

function publicInfo(info) {
  const { id, name, lat, lng, speed, heading, acc, ts } = info;
  return { id, name, lat, lng, speed, heading, acc, ts };
}

function cleanStr(v, max) {
  return String(v == null ? '' : v).replace(/[\u0000-\u001f]/g, '').trim().slice(0, max);
}

function num(v) {
  const n = Number(v);
  return Number.isFinite(n) ? n : null;
}

// ---------------------------------------------------------------- HTTP

function handleUpload(req, res, url) {
  const code = cleanStr(url.searchParams.get('room'), 12).toUpperCase();
  if (!ROOM_RE.test(code)) return json(res, 400, { error: 'bad room code' });
  const declared = Number(req.headers['content-length'] || 0);
  if (declared > MAX_TRACK_BYTES) return json(res, 413, { error: 'song too large (max 40 MB)' });

  const trackId = crypto.randomBytes(8).toString('hex');
  const file = path.join(TRACK_DIR, trackId);
  const out = fs.createWriteStream(file);
  let size = 0;
  let failed = false;

  req.on('data', (chunk) => {
    size += chunk.length;
    if (size > MAX_TRACK_BYTES && !failed) {
      failed = true;
      out.destroy();
      fs.rm(file, { force: true }, () => {});
      json(res, 413, { error: 'song too large (max 40 MB)' });
      req.destroy();
    }
  });
  req.pipe(out);
  out.on('finish', () => {
    if (failed) return;
    if (size === 0) {
      fs.rm(file, { force: true }, () => {});
      return json(res, 400, { error: 'empty upload' });
    }
    getRoom(code).tracks.add(trackId);
    json(res, 200, { trackId, size });
  });
  out.on('error', () => {
    if (!failed) json(res, 500, { error: 'write failed' });
    failed = true;
  });
}

function handleTrack(req, res, trackId) {
  if (!/^[a-f0-9]{16}$/.test(trackId)) return json(res, 404, { error: 'not found' });
  const file = path.join(TRACK_DIR, trackId);
  fs.stat(file, (err, st) => {
    if (err) return json(res, 404, { error: 'not found' });
    const range = req.headers.range;
    const m = range && /^bytes=(\d*)-(\d*)$/.exec(range);
    if (m && (m[1] || m[2])) {
      let start = m[1] ? Number(m[1]) : st.size - Number(m[2]);
      let end = m[1] && m[2] ? Number(m[2]) : st.size - 1;
      start = Math.max(0, start);
      end = Math.min(end, st.size - 1);
      if (start > end) {
        res.writeHead(416, { 'Content-Range': `bytes */${st.size}` });
        return res.end();
      }
      res.writeHead(206, {
        'Content-Type': 'application/octet-stream',
        'Content-Length': end - start + 1,
        'Content-Range': `bytes ${start}-${end}/${st.size}`,
        'Accept-Ranges': 'bytes',
      });
      fs.createReadStream(file, { start, end }).pipe(res);
    } else {
      res.writeHead(200, {
        'Content-Type': 'application/octet-stream',
        'Content-Length': st.size,
        'Accept-Ranges': 'bytes',
      });
      fs.createReadStream(file).pipe(res);
    }
  });
}

function json(res, status, obj) {
  if (res.headersSent) return;
  const body = JSON.stringify(obj);
  res.writeHead(status, { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body) });
  res.end(body);
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://localhost');
  if (req.method === 'GET' && (url.pathname === '/health' || url.pathname === '/')) {
    let online = 0;
    for (const r of rooms.values()) online += r.members.size;
    return json(res, 200, { ok: true, app: 'convoy', rooms: rooms.size, online });
  }
  if (req.method === 'POST' && url.pathname === '/upload') return handleUpload(req, res, url);
  const t = /^\/track\/([^/]+)$/.exec(url.pathname);
  if (req.method === 'GET' && t) return handleTrack(req, res, t[1]);
  json(res, 404, { error: 'not found' });
});

// ---------------------------------------------------------------- WebSocket

const wss = new WebSocketServer({ server, path: '/ws', maxPayload: 64 * 1024 });

wss.on('connection', (ws) => {
  ws.isAlive = true;
  ws.member = null; // { id, code }
  ws.on('pong', () => { ws.isAlive = true; });

  ws.on('message', (data, isBinary) => {
    if (isBinary) return relayAudio(ws, data);
    let msg;
    try { msg = JSON.parse(data.toString()); } catch { return; }
    if (!msg || typeof msg.t !== 'string') return;
    if (msg.t === 'ping') return send(ws, { t: 'pong', c: msg.c, s: Date.now() });
    if (msg.t === 'join') return handleJoin(ws, msg);
    if (!ws.member) return send(ws, { t: 'error', msg: 'join first' });
    const room = rooms.get(ws.member.code);
    const entry = room && room.members.get(ws.member.id);
    if (!entry || entry.ws !== ws) return;
    switch (msg.t) {
      case 'loc': return handleLoc(room, entry.info, msg);
      case 'music': return handleMusic(room, entry.info, msg);
      case 'chat': {
        const text = cleanStr(msg.text, 300);
        if (text) broadcast(room, { t: 'chat', id: entry.info.id, from: entry.info.name, text, ts: Date.now() });
        return;
      }
      default: return;
    }
  });

  ws.on('close', () => leave(ws));
  ws.on('error', () => {});
});

function handleJoin(ws, msg) {
  const code = cleanStr(msg.room, 12).toUpperCase();
  const id = cleanStr(msg.id, 40);
  const name = cleanStr(msg.name, 24) || 'Rider';
  if (!ROOM_RE.test(code) || !id) return send(ws, { t: 'error', msg: 'bad room or id' });
  if (ws.member) leave(ws);

  const room = getRoom(code);
  room.emptySince = null;
  const old = room.members.get(id);
  let info = { id, name, lat: null, lng: null, speed: null, heading: null, acc: null, ts: 0 };
  if (old) {
    info = { ...old.info, name }; // reconnect: keep last known location
    old.ws.member = null;
    try { old.ws.close(4000, 'replaced'); } catch {}
  }
  room.members.set(id, { ws, info });
  ws.member = { id, code };

  send(ws, {
    t: 'welcome',
    id,
    room: code,
    serverTime: Date.now(),
    members: [...room.members.values()].filter((m) => m.info.id !== id).map((m) => publicInfo(m.info)),
    music: room.music,
  });
  broadcast(room, { t: 'member', m: publicInfo(info) }, id);
}

function handleLoc(room, info, msg) {
  const lat = num(msg.lat);
  const lng = num(msg.lng);
  if (lat === null || lng === null || Math.abs(lat) > 90 || Math.abs(lng) > 180) return;
  info.lat = lat;
  info.lng = lng;
  info.speed = num(msg.speed); // km/h
  info.heading = num(msg.heading);
  info.acc = num(msg.acc);
  info.ts = Date.now();
  broadcast(room, { t: 'member', m: publicInfo(info) }, info.id);
}

/** Lead time for scheduled play/seek. Must exceed one-way latency to the slowest phone (Render Singapore ↔ India ~50-150 ms). */
const START_LEAD_MS = 400;

function handleMusic(room, info, msg) {
  const now = Date.now();
  const pos = Math.max(0, num(msg.pos) || 0);
  const a = msg.a;
  // One DJ per room: whoever loaded the song controls it while they're still in the room.
  const dj = room.music && room.music.djId;
  if (dj && dj !== info.id && room.members.has(dj)) return;
  if (a === 'load') {
    const trackId = cleanStr(msg.trackId, 16);
    if (!room.tracks.has(trackId)) return;
    room.music = {
      trackId,
      title: cleanStr(msg.title, 80) || 'Song',
      url: `/track/${trackId}`,
      playing: false,
      pos: 0,
      at: now,
      by: info.name,
      djId: info.id,
    };
  } else if (!room.music) {
    return;
  } else if (a === 'play') {
    // Start slightly in the future so every phone gets the message first and starts together
    // (scheduled start, as in beatsync). Phones wait until `at`, then play from `pos`.
    Object.assign(room.music, { playing: true, pos, at: now + START_LEAD_MS, by: info.name });
  } else if (a === 'pause') {
    Object.assign(room.music, { playing: false, pos, at: now, by: info.name });
  } else if (a === 'seek') {
    Object.assign(room.music, { pos, at: room.music.playing ? now + START_LEAD_MS : now, by: info.name });
  } else if (a === 'stop') {
    room.music = null;
  } else {
    return;
  }
  broadcast(room, { t: 'music', s: room.music });
}

function relayAudio(ws, data) {
  if (!ws.member || data.length === 0 || data.length > 4096) return;
  const room = rooms.get(ws.member.code);
  const entry = room && room.members.get(ws.member.id);
  if (!entry || entry.ws !== ws) return;
  const idBuf = Buffer.from(ws.member.id, 'utf8');
  const frame = Buffer.concat([Buffer.from([idBuf.length]), idBuf, data]);
  for (const [id, m] of room.members) {
    if (id !== ws.member.id && m.ws.readyState === m.ws.OPEN) m.ws.send(frame, { binary: true });
  }
}

function leave(ws) {
  if (!ws.member) return;
  const { id, code } = ws.member;
  ws.member = null;
  const room = rooms.get(code);
  if (!room) return;
  const entry = room.members.get(id);
  if (!entry || entry.ws !== ws) return;
  room.members.delete(id);
  broadcast(room, { t: 'left', id });
  if (room.members.size === 0) room.emptySince = Date.now();
}

// heartbeat + room cleanup
setInterval(() => {
  for (const ws of wss.clients) {
    if (!ws.isAlive) { ws.terminate(); continue; }
    ws.isAlive = false;
    try { ws.ping(); } catch {}
  }
  const now = Date.now();
  for (const [code, room] of rooms) {
    if (room.members.size === 0 && room.emptySince && now - room.emptySince > ROOM_TTL_MS) {
      for (const t of room.tracks) fs.rm(path.join(TRACK_DIR, t), { force: true }, () => {});
      rooms.delete(code);
    }
  }
}, 25000).unref();

server.listen(PORT, () => console.log(`Convoy server listening on :${PORT}`));

module.exports = { server };
