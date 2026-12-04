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
      case 'dest': {
        // Shared destination ("Send to group" from place search); null clears it. Late joiners get it in welcome.
        if (msg.clear) room.dest = null;
        else {
          const lat = num(msg.lat), lng = num(msg.lng), name = cleanStr(msg.name, 80);
          if (lat === null || lng === null || Math.abs(lat) > 90 || Math.abs(lng) > 180 || !name) return;
          room.dest = { name, lat, lng, by: entry.info.name, at: Date.now() };
        }
        broadcast(room, { t: 'dest', d: room.dest });
        return;
      }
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
  // caps: features this app version supports ('stream' = can play live music frames)
  const caps = new Set(Array.isArray(msg.caps) ? msg.caps.slice(0, 8).map(String) : []);
  room.members.set(id, { ws, info, caps });
  ws.member = { id, code };

  send(ws, {
    t: 'welcome',
    id,
    room: code,
    serverTime: Date.now(),
    members: [...room.members.values()].filter((m) => m.info.id !== id).map((m) => publicInfo(m.info)),
    music: room.music,
    dest: room.dest || null,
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

const LINK_RE = /^https:\/\/(open\.spotify\.com|spotify\.link|music\.apple\.com|music\.youtube\.com|(www\.|m\.)?youtube\.com|youtu\.be)\//;

/**
 * Same song on every service, from free public sources (song.link's free API was shut down):
 * read "song + artist" from the shared link, then build a link for each app.
 * Apple Music gets an exact link (iTunes Search API); Spotify / YouTube Music open their search
 * for "song artist", where the right track is the top result. Never throws.
 */
async function resolveLink(url) {
  try {
    const meta = await linkMeta(url);
    if (!meta) return { title: 'Song' };
    const q = [meta.song, meta.artist].filter(Boolean).join(' ');
    const host = new URL(url).hostname;
    const links = {
      spotify: /spotify/.test(host) ? url : 'https://open.spotify.com/search/' + encodeURIComponent(q),
      youtubeMusic: /youtu/.test(host) ? url.replace('://www.youtube.com', '://music.youtube.com').replace('://youtu.be/', '://music.youtube.com/watch?v=')
        : 'https://music.youtube.com/search?q=' + encodeURIComponent(q),
    };
    links.appleMusic = /apple/.test(host) ? url : await appleMusicUrl(q);
    if (!links.appleMusic) delete links.appleMusic;
    const title = [meta.song, meta.artist].filter(Boolean).join(' – ').slice(0, 80) || 'Song';
    return { title, links };
  } catch {
    return { title: 'Song' };
  }
}

async function getText(url) {
  const r = await fetch(url, { headers: { 'User-Agent': 'Mozilla/5.0' }, signal: AbortSignal.timeout(8000) });
  if (!r.ok) throw new Error('HTTP ' + r.status);
  return r.text();
}

const decodeHtml = (t) => t.replace(/&amp;/g, '&').replace(/&#x27;|&#39;/g, "'").replace(/&quot;/g, '"').replace(/&lt;/g, '<').replace(/&gt;/g, '>');

async function linkMeta(url) {
  const host = new URL(url).hostname;
  if (/spotify/.test(host)) {
    const html = await getText(url);
    const og = (p) => { const m = html.match(new RegExp(`<meta property="og:${p}" content="([^"]*)"`)); return m ? decodeHtml(m[1]) : ''; };
    return { song: og('title'), artist: og('description').split(' · ')[0] }; // "Artist · Album · Song · Year"
  }
  if (/youtu/.test(host)) {
    const j = JSON.parse(await getText('https://www.youtube.com/oembed?format=json&url=' + encodeURIComponent(url)));
    const artist = String(j.author_name || '').replace(/ - Topic$/, '');
    let song = String(j.title || '').replace(/\s*[([](official|lyric|audio|video|4k|hd|visualizer)[^)\]]*[)\]]/gi, '').trim();
    if (artist && song.toLowerCase().startsWith(artist.toLowerCase() + ' - ')) song = song.slice(artist.length + 3);
    return { song, artist };
  }
  if (/apple/.test(host)) {
    const u = new URL(url);
    const id = u.searchParams.get('i') || u.pathname.split('/').pop();
    if (!/^\d+$/.test(id)) return null;
    const j = JSON.parse(await getText(`https://itunes.apple.com/lookup?id=${id}&country=in`));
    const t = (j.results || [])[0];
    return t ? { song: t.trackName || t.collectionName, artist: t.artistName } : null;
  }
  return null;
}

async function appleMusicUrl(q) {
  try {
    const j = JSON.parse(await getText('https://itunes.apple.com/search?entity=song&limit=1&country=in&term=' + encodeURIComponent(q)));
    const t = (j.results || [])[0];
    return t && t.trackViewUrl ? t.trackViewUrl.split('&uo=')[0] : null;
  } catch {
    return null;
  }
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
  } else if (a === 'stream') {
    // Live music: the DJ's phone captures whatever its music app plays and streams it (see relayAudio).
    room.music = { kind: 'stream', title: `Live from ${info.name}'s phone`, playing: true, pos: 0, at: now, by: info.name, djId: info.id };
  } else if (a === 'link') {
    // Streaming-app song: everyone opens it in their own app (Spotify / Apple Music / YouTube Music).
    const url = cleanStr(msg.url, 400);
    if (!LINK_RE.test(url)) return;
    const music = { kind: 'link', url, title: 'Finding song…', links: {}, playing: true, pos: 0, at: now, by: info.name, djId: info.id };
    room.music = music;
    resolveLink(url).then((r) => {
      if (room.music !== music) return; // DJ moved on meanwhile
      Object.assign(music, r);
      broadcast(room, { t: 'music', s: music });
    });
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

const STREAM_MAGIC = Buffer.from('CVM1');

function relayAudio(ws, data) {
  if (!ws.member || data.length === 0 || data.length > 4096) return;
  const room = rooms.get(ws.member.code);
  const entry = room && room.members.get(ws.member.id);
  if (!entry || entry.ws !== ws) return;
  // Live music frames start with STREAM_MAGIC: only the streaming DJ may send them, and only
  // phones that announced 'stream' get them (older apps would play them as voice noise).
  const isStream = data.length > STREAM_MAGIC.length && data.subarray(0, STREAM_MAGIC.length).equals(STREAM_MAGIC);
  if (isStream && !(room.music && room.music.kind === 'stream' && room.music.djId === ws.member.id)) return;
  const idBuf = Buffer.from(ws.member.id, 'utf8');
  const frame = Buffer.concat([Buffer.from([idBuf.length]), idBuf, data]);
  for (const [id, m] of room.members) {
    if (id === ws.member.id || m.ws.readyState !== m.ws.OPEN) continue;
    if (isStream && !(m.caps && m.caps.has('stream'))) continue;
    m.ws.send(frame, { binary: true });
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
