import { readFile, readdir } from 'node:fs/promises';
import { gunzipSync } from 'node:zlib';
const secret=process.env.DeepSeek;
if (!secret) throw Error('Missing audit input');
let count=0;
async function walk(url){for(const e of await readdir(url,{withFileTypes:true})){const f=new URL(encodeURIComponent(e.name)+(e.isDirectory()?'/':''),url);if(e.isDirectory()){await walk(f);continue;}if(!e.isFile())continue;const raw=await readFile(f),b=e.name.endsWith('.gz')?gunzipSync(raw):raw;if(b.includes(secret)||b.includes(Buffer.from(secret).toString('hex'))||b.includes(Buffer.from(secret).toString('base64')))throw Error('Credential detected in archive');count++;}}
await walk(new URL('./',import.meta.url));console.log('Wave 4 v2 archive credential scan: clean ('+count+' files; gzip expanded)');
