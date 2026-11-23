import { writeFile } from 'node:fs/promises';
const key=process.env.DeepSeek;if(!key?.trim())throw Error('Missing credential');
const record={at:new Date().toISOString(),method:'GET /models',required:'deepseek-flash'};
const started=Date.now();
try {const res=await fetch('https://api.deepseek.com/models',{headers:{Authorization:`Bearer ${key}`},redirect:'error',signal:AbortSignal.timeout(18000)});record.status=res.status;
if(res.ok)record.exact=(await res.json()).data.some(v=>v.id===record.required);
} catch {record.unreachable=true;}
record.elapsedMs=Date.now()-started;await writeFile(new URL('./provider-preflight.json',import.meta.url),JSON.stringify(record,null,2)+'\n',{flag:'wx'});
console.log(record.status, record.exact);if(!record.exact)process.exitCode=1;
