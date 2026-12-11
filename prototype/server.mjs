import http from 'node:http';
import { timingSafeEqual } from 'node:crypto';
import { mkdir, writeFile } from 'node:fs/promises';
import { randomUUID } from 'node:crypto';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

export function authorized(header, token) {
  if (!token || token.length < 32 || typeof header !== 'string') return false;
  const a = Buffer.from(header), b = Buffer.from('Bearer ' + token);
  return a.length === b.length && timingSafeEqual(a,b);
}
export function isJpeg(b) {
  return b.length >= 4 && b[0] === 255 && b[1] === 216 && b[b.length-2] === 255 && b[b.length-1] === 217;
}
export function createServer({token, directory}) {
  if (!token || token.length < 32) throw new Error('MEDIA_TOKEN must have at least 32 characters');
  return http.createServer(async (req,res) => {
    const reply = (status,data) => {res.writeHead(status,{'Content-Type':'application/json','Cache-Control':'no-store'});res.end(JSON.stringify(data));};
    if (req.method === 'GET' && req.url === '/health') return reply(200,{ok:true});
    if (!authorized(req.headers.authorization,token)) return reply(401,{error:'unauthorized'});
    if (req.method !== 'POST' || req.url !== '/photos') return reply(404,{error:'not found'});
    if (req.headers['content-type'] !== 'image/jpeg') return reply(415,{error:'JPEG required'});
    try {
      let size=0; const chunks=[];
      for await (const chunk of req) {
        size+=chunk.length;
        if(size>8*1024*1024){reply(413,{error:'too large'});return;}
        chunks.push(chunk);
      }
      const bytes=Buffer.concat(chunks);
      if(!isJpeg(bytes)) return reply(400,{error:'invalid JPEG markers'});
      await mkdir(directory,{recursive:true,mode:0o700});
      const id=randomUUID();
      await writeFile(path.join(directory,id+'.jpg'),bytes,{flag:'wx',mode:0o600});
      return reply(201,{id});
    } catch { if(!res.headersSent) reply(500,{error:'storage failure'}); }
  });
}
if(process.argv[1] && path.resolve(process.argv[1])===fileURLToPath(import.meta.url)){
  createServer({token:process.env.MEDIA_TOKEN,directory:process.env.MEDIA_DIRECTORY||'media-data'}).listen(8080,'127.0.0.1');
}
