import test from 'node:test';
import assert from 'node:assert/strict';
import { once } from 'node:events';
import { WebSocket } from 'ws';
import { createRelay } from './server.mjs';
import { randomBytes } from 'node:crypto';

test('voice route relays audio only within the joined room', async () => {
  const relay = createRelay();
  const clients = [];
  try {
    const address = await relay.listen(0, '127.0.0.1');
    const room = randomBytes(32).toString('base64url');
    async function join(key) {
      const ws = new WebSocket('ws://127.0.0.1:' + address.port + '/voice');
      clients.push(ws);
      await once(ws, 'open');
      const reply = once(ws, 'message');
      ws.send(JSON.stringify({op:'join',room:key}));
      const [data] = await reply;
      const joined = JSON.parse(data.toString());
      assert.equal(joined.op,'joined');
      return {ws,id:joined.id};
    }
    const a = await join(room);
    const b = await join(room);
    const c = await join(randomBytes(32).toString('base64url'));
    let leaked = false;
    c.ws.on('message', () => { leaked = true; });
    const packet = once(b.ws,'message');
    a.ws.send(Buffer.from([1,2,3]));
    const [data,binary] = await packet;
    assert.equal(binary,true);
    assert.equal(data.subarray(0,16).toString('hex'),a.id);
    assert.deepEqual(data.subarray(16),Buffer.from([1,2,3]));
    await new Promise(resolve => setTimeout(resolve,100));
    assert.equal(leaked,false);
  } finally {
    for (const ws of clients) ws.terminate();
    await relay.close();
  }
});
