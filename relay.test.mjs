import { test } from 'node:test';
import assert from 'node:assert/strict';
import { generateKeyPairSync, randomBytes, sign, createHash } from 'node:crypto';
import { WebSocket } from 'ws';
import { createRelay } from './server.mjs';

class Wire {
  constructor(url) {
    this.ws = new WebSocket(url); this.messages=[]; this.waiters=[];
    this.ws.on('message',(data,binary)=>{this.messages.push(binary?data:JSON.parse(data));this.flush();});
    this.ws.on('error',()=>{});
  }
  flush(){for(const waiter of [...this.waiters]){const n=this.messages.findIndex(waiter.match);if(n>=0){this.waiters.splice(this.waiters.indexOf(waiter),1);clearTimeout(waiter.timer);waiter.resolve(this.messages.splice(n,1)[0]);}}}
  next(match){return new Promise((resolve,reject)=>{const waiter={match,resolve};waiter.timer=setTimeout(()=>reject(new Error('relay response timed out')),3000);this.waiters.push(waiter);this.flush();});}
  op(op){return this.next(m=>!Buffer.isBuffer(m)&&m.op===op);}
  send(body){this.ws.send(JSON.stringify(body));}
  close(){this.ws.terminate();}
}
function profile(){const pair=generateKeyPairSync('ed25519'),pub=pair.publicKey.export({format:'der',type:'spki'});return {...pair,publicKey:pub.toString('base64url'),node:createHash('sha256').update(pub).digest('hex'),admission:randomBytes(32).toString('base64url')};}
function registration(p,nonce){return {op:'listen',publicKey:p.publicKey,admission:p.admission,signature:sign(null,Buffer.from(`DirectFriendsRelay-v1\n${nonce}\n${p.admission}`),p.privateKey).toString('base64url')};}
async function fixture(t){const relay=createRelay();const a=await relay.listen(0,'127.0.0.1');t.after(()=>relay.close());const wires=[];t.after(()=>wires.forEach(w=>w.close()));return {relay,url:`ws://127.0.0.1:${a.port}/relay`,async wire(){const w=new Wire(this.url);wires.push(w);w.challenge=await w.op('challenge');return w;}};}

test('signed registration, authenticated pairing, binary forwarding and channel closure',async t=>{
  const f=await fixture(t),p=profile(),owner=await f.wire();owner.send(registration(p,owner.challenge.nonce));assert.equal((await owner.op('registered')).node,p.node);
  const dial=await f.wire();dial.send({op:'dial',node:p.node,admission:p.admission});const incoming=await owner.op('incoming');
  const accept=await f.wire();accept.send({op:'accept',ticket:incoming.ticket});await Promise.all([dial.op('ready'),accept.op('ready')]);
  const bytes=randomBytes(32768);dial.ws.send(bytes);assert.deepEqual(await accept.next(Buffer.isBuffer),bytes);
  accept.ws.send(Buffer.from('reply'));assert.equal((await dial.next(Buffer.isBuffer)).toString(),'reply');
  const closed=new Promise(resolve=>accept.ws.once('close',resolve));dial.send({op:'end'});await accept.op('end');await closed;
});
test('invalid signature and replay cannot replace a registered node; wrong admission and offline node fail',async t=>{
  const f=await fixture(t),p=profile(),owner=await f.wire(),valid=registration(p,owner.challenge.nonce);owner.send(valid);await owner.op('registered');
  const replay=await f.wire();replay.send(valid);assert.match((await replay.op('error')).message,/Подпись/);
  const wrong=await f.wire();wrong.send({op:'dial',node:p.node,admission:randomBytes(32).toString('base64url')});assert.match((await wrong.op('error')).message,/недействителен/);
  const offline=await f.wire();offline.send({op:'dial',node:profile().node,admission:p.admission});assert.match((await offline.op('error')).message,/не подключён/);
  const bad=await f.wire();bad.send({op:'accept',ticket:'x'.repeat(32)});assert.match((await bad.op('error')).message,/закрыто/);
  assert.equal(f.relay.wss.clients.size>0,true);
});
test('a fresh valid profile reconnect replaces its previous registration',async t=>{
  const f=await fixture(t),p=profile(),one=await f.wire();one.send(registration(p,one.challenge.nonce));await one.op('registered');
  const replaced=new Promise(resolve=>one.ws.once('close',code=>resolve(code)));
  const two=await f.wire();two.send(registration(p,two.challenge.nonce));await two.op('registered');assert.equal(await replaced,4001);
  const dial=await f.wire();dial.send({op:'dial',node:p.node,admission:p.admission});assert.equal((await two.op('incoming')).ticket.length,32);
});
