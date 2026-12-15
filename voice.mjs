import { WebSocket, WebSocketServer } from 'ws';
import { randomBytes } from 'node:crypto';

// Attach to a dedicated /voice upgrade route, not the existing /relay handler.
export function createVoiceRelay() {
  const wss = new WebSocketServer({noServer:true,maxPayload:2048,perMessageDeflate:false});
  const rooms = new Map();
  wss.on('connection', ws => {
    let room, id = randomBytes(16), tokens = 60, last = Date.now();
    ws.alive = true;
    const timeout = setTimeout(()=>ws.close(1008,'Join required'),5000);
    ws.on('pong',()=>ws.alive=true);
    ws.on('error',()=>{});
    ws.on('message',(data,binary)=>{
      const now=Date.now();
      tokens=Math.min(60,tokens+(now-last)*0.055); last=now;
      if(tokens<1) return ws.close(1008,'Rate limit');
      tokens--;
      if(!room){
        if(binary || data.length>256) return ws.close(1008);
        let msg; try {msg=JSON.parse(data.toString());} catch {return ws.close(1008);}
        if(!msg || msg.op!=='join' || typeof msg.room!=='string' || !/^[A-Za-z0-9_-]{43}$/.test(msg.room)) return ws.close(1008);
        let group=rooms.get(msg.room);
        if(!group){if(rooms.size>=32)return ws.close(1013);group=new Set();rooms.set(msg.room,group);}
        if(group.size>=8)return ws.close(1013);
        room=msg.room;group.add(ws);clearTimeout(timeout);
        ws.send(JSON.stringify({op:'joined',id:id.toString('hex')}));
        return;
      }
      if(!binary || data.length<1 || data.length>1275)return ws.close(1008);
      const packet=Buffer.concat([id,data]);
      for(const peer of rooms.get(room)||[])if(peer!==ws && peer.readyState===WebSocket.OPEN && peer.bufferedAmount<16384)peer.send(packet,{binary:true},()=>{});
    });
    ws.on('close',()=>{clearTimeout(timeout);if(room){const group=rooms.get(room);group?.delete(ws);if(group?.size===0)rooms.delete(room);}});
  });
  const heartbeat=setInterval(()=>{for(const ws of wss.clients){if(!ws.alive)ws.terminate();else{ws.alive=false;ws.ping();}}},30000);
  heartbeat.unref();
  return { upgrade(req,socket,head){if(wss.clients.size>=64){socket.end('HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\n\r\n');return;}wss.handleUpgrade(req,socket,head,ws=>wss.emit('connection',ws));},close(){clearInterval(heartbeat);for(const ws of wss.clients)ws.terminate();wss.close();}};
}
