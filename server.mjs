import http from 'node:http';
import { randomBytes, createHash, createPublicKey, verify, timingSafeEqual } from 'node:crypto';
import { pathToFileURL } from 'node:url';
import { WebSocket, WebSocketServer } from 'ws';

import { createVoiceRelay } from './voice.mjs';

const OPEN = WebSocket.OPEN;
const keyPattern = /^[A-Za-z0-9_-]{43}$/;
const nodePattern = /^[a-f0-9]{64}$/;
const signatureText = (nonce, admission) => Buffer.from(`DirectFriendsRelay-v1\n${nonce}\n${admission}`, 'utf8');

export function createRelay(options = {}) {
  const voice = createVoiceRelay();
  const maxConnections = Number(options.maxConnections ?? process.env.MAX_CONNECTIONS ?? 128);
  const maxNodes = Number(options.maxNodes ?? process.env.MAX_NODES ?? 32);
  const maxPerIp = Number(options.maxPerIp ?? process.env.MAX_PER_IP ?? 32);
  const nodes = new Map(), pending = new Map(), byIp = new Map();
  const server = http.createServer((req, res) => {
    res.setHeader('Cache-Control', 'no-store');
    res.setHeader('X-Content-Type-Options', 'nosniff');
    if (req.url === '/health' || req.url === '/healthz') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ service: 'DirectFriendsRelay', protocol: 1, version: '0.3.1', online: nodes.size, pending: pending.size }));
    } else if (req.url === '/') {
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
      res.end('<!doctype html><html lang="ru"><meta charset="utf-8"><meta name="viewport" content="width=device-width"><title>Direct Friends Relay</title><body style="background:#111927;color:#e5edf8;font:18px system-ui;max-width:760px;margin:10vh auto;padding:24px"><h1>Direct Friends Relay</h1><p>Сервер связи запущен. В моде укажите адрес этого сервиса с протоколом <b>wss://</b> и путём <b>/relay</b>.</p><p>Заявки, чат и игровые соединения проходят через сервер в зашифрованном виде. Входящие порты на компьютерах игроков не нужны.</p><p>Сервер не хранит историю переписок и не обеспечивает доставку, пока получатель не запустил мод.</p><a style="color:#7eb8ff" href="/health">Проверить состояние</a></body></html>');
    } else { res.writeHead(404); res.end(); }
  });
  const wss = new WebSocketServer({ noServer: true, maxPayload: 65536, perMessageDeflate: false });
  server.on('upgrade', (req, socket, head) => {
    const path = req.url?.split('?')[0];
    if (path === '/voice') return voice.upgrade(req, socket, head);
    const ip = req.socket.remoteAddress || 'unknown';
    if (path !== '/relay' || wss.clients.size >= maxConnections || (byIp.get(ip) || 0) >= maxPerIp) {
      socket.end('HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\n\r\n'); return;
    }
    wss.handleUpgrade(req, socket, head, ws => { ws.ip = ip; wss.emit('connection', ws); });
  });
  function send(ws, value) { if (ws.readyState === OPEN) ws.send(JSON.stringify(value)); }
  function fail(ws, message, code = 4000) {
    send(ws, { op: 'error', message });
    if (ws.readyState === OPEN) ws.close(code, 'Direct Friends relay error');
  }
  function cancelPending(ticket, message) {
    const item = pending.get(ticket); if (!item) return;
    pending.delete(ticket); clearTimeout(item.timer);
    fail(item.dial, message);
  }
  function pair(a, b) {
    a.role = b.role = 'pipe'; a.peer = b; b.peer = a;
    clearTimeout(a.handshakeTimer); clearTimeout(b.handshakeTimer);
    send(a, { op: 'ready' }); send(b, { op: 'ready' });
  }
  wss.on('connection', ws => {
    byIp.set(ws.ip, (byIp.get(ws.ip) || 0) + 1);
    ws.role = 'new'; ws.alive = true; ws.nonce = randomBytes(32).toString('base64url');
    ws.handshakeTimer = setTimeout(() => fail(ws, 'Превышено время подключения'), 15000);
    send(ws, { op: 'challenge', nonce: ws.nonce, protocol: 1 });
    ws.on('pong', () => { ws.alive = true; });
    ws.on('message', (data, binary) => {
      try {
        if (ws.role === 'pipe') {
          if (!binary && data.toString('utf8') === '{"op":"end"}') {
            if(ws.peer && ws.peer.readyState === OPEN){send(ws.peer,{op:'end'});ws.peer.close(1000);}
            ws.close(1000);return;
          }
          if (!binary) return fail(ws, 'В игровом канале ожидаются двоичные данные');
          const peer = ws.peer;
          if (!peer || peer.readyState !== OPEN) return ws.close(1000);
          if (peer.bufferedAmount > 1048576) return fail(ws, 'Слишком медленное соединение', 4008);
          peer.send(data, { binary: true }, error => { if (error) ws.close(1011); });
          return;
        }
        if (binary || data.length > 4096) return fail(ws, 'Неверное управляющее сообщение');
        const message = JSON.parse(data.toString('utf8'));
        if (ws.role === 'listener') {
          if (message.op === 'ping') { send(ws, { op: 'pong' }); return; }
          return fail(ws, 'Неизвестная команда');
        }
        if (ws.role !== 'new') return fail(ws, 'Подключение уже обрабатывается');
        if (message.op === 'listen') {
          if (typeof message.publicKey !== 'string' || typeof message.signature !== 'string' || !keyPattern.test(message.admission || '')) return fail(ws, 'Неверные ключи профиля');
          const pub = Buffer.from(message.publicKey, 'base64url');
          if (pub.length !== 44) return fail(ws, 'Неверный открытый ключ');
          const node = createHash('sha256').update(pub).digest('hex');
          const publicKey = createPublicKey({ key: pub, format: 'der', type: 'spki' });
          if (publicKey.asymmetricKeyType !== 'ed25519' || !verify(null, signatureText(ws.nonce, message.admission), publicKey, Buffer.from(message.signature, 'base64url'))) return fail(ws, 'Подпись профиля не прошла проверку');
          if (!nodes.has(node) && nodes.size >= maxNodes) return fail(ws, 'Сервер связи заполнен');
          const previous = nodes.get(node);
          if (previous && previous !== ws) {send(previous,{op:'replaced'});previous.close(4001, 'Профиль подключён в другом окне');}
          ws.node = node; ws.admission = Buffer.from(message.admission, 'base64url'); ws.role = 'listener';
          clearTimeout(ws.handshakeTimer); nodes.set(node, ws); send(ws, { op: 'registered', node, protocol: 1 });
        } else if (message.op === 'dial') {
          if (!nodePattern.test(message.node || '') || !keyPattern.test(message.admission || '')) return fail(ws, 'Неверный код друга');
          const owner = nodes.get(message.node);
          if (!owner || owner.readyState !== OPEN) return fail(ws, 'Друг не подключён к серверу связи');
          const admission = Buffer.from(message.admission, 'base64url');
          if (admission.length !== owner.admission.length || !timingSafeEqual(admission, owner.admission)) return fail(ws, 'Код друга устарел или недействителен');
          if ([...pending.values()].filter(item => item.owner === owner).length >= 8) return fail(ws, 'Друг обрабатывает слишком много подключений');
          const ticket = randomBytes(24).toString('base64url');
          ws.role = 'waiting'; ws.ticket = ticket;
          const timer = setTimeout(() => cancelPending(ticket, 'Друг не ответил на подключение'), 12000);
          pending.set(ticket, { owner, dial: ws, timer });
          send(ws, { op: 'waiting' }); send(owner, { op: 'incoming', ticket });
        } else if (message.op === 'accept') {
          if (typeof message.ticket !== 'string' || message.ticket.length !== 32) return fail(ws, 'Неверный ключ канала');
          const item = pending.get(message.ticket);
          if (!item || item.owner.readyState !== OPEN || item.dial.readyState !== OPEN) return fail(ws, 'Подключение уже закрыто');
          pending.delete(message.ticket); clearTimeout(item.timer); pair(item.dial, ws);
        } else fail(ws, 'Неизвестная роль подключения');
      } catch { fail(ws, 'Не удалось обработать подключение'); }
    });
    ws.on('error', () => {});
    ws.on('close', () => {
      clearTimeout(ws.handshakeTimer);
      byIp.set(ws.ip, Math.max(0, (byIp.get(ws.ip) || 1) - 1));
      if (byIp.get(ws.ip) === 0) byIp.delete(ws.ip);
      if (ws.node && nodes.get(ws.node) === ws) nodes.delete(ws.node);
      if (ws.ticket) cancelPending(ws.ticket, 'Соединение закрыто');
      for (const [ticket, item] of pending) if (item.owner === ws) cancelPending(ticket, 'Друг отключился от сервера связи');
      if (ws.peer && ws.peer.readyState === OPEN) ws.peer.close(1000, 'Собеседник закрыл соединение');
    });
  });
  const heartbeat = setInterval(() => {
    for (const ws of wss.clients) {
      if (!ws.alive) { ws.terminate(); continue; }
      ws.alive = false; if (ws.readyState === OPEN) ws.ping();
    }
  }, 30000); heartbeat.unref();
  return {
    server, wss,
    async listen(port = Number(process.env.PORT || 8080), host = '0.0.0.0') { await new Promise(resolve => server.listen(port, host, resolve)); return server.address(); },
    async close() { voice.close(); clearInterval(heartbeat); for (const ws of wss.clients) ws.terminate(); for (const item of pending.values()) clearTimeout(item.timer); pending.clear(); nodes.clear(); await new Promise(resolve => server.close(resolve)); }
  };
}
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const relay = createRelay();
  relay.listen().then(address => console.log(`Direct Friends Relay 0.3.1 listening on ${address.port}`));
  for (const signal of ['SIGINT', 'SIGTERM']) process.on(signal, () => { relay.close().finally(() => process.exit(0)); });
}
