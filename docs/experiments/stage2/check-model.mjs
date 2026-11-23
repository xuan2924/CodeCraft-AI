// Launch in a fresh child with the specified credential in memory. Never log raw response/headers.
import { writeFile } from 'node:fs/promises';
const key = process.env.DeepSeek;
if (!key?.trim()) throw Error('Missing experiment credential');
const out = { at: new Date().toISOString(), method: 'GET /models', required: 'deepseek-flash', credentialSource: 'Windows User (child process)', requests: [] };
for (let attempt = 0; attempt < 2; attempt++) {
  const start = Date.now(); let retry = false;
  try {
    const res = await fetch('https://api.deepseek.com/models', { redirect: 'error', signal: AbortSignal.timeout(18000), headers: { Authorization: `Bearer ${key}` } });
    const record = { status: res.status, elapsedMs: Date.now() - start };
    if (res.ok) {
      const data = (await res.json()).data;
      record.ids = data.map(x => x.id).filter(id => typeof id === 'string' && /^[a-zA-Z0-9._:-]{1,80}$/.test(id) && !id.includes(key));
      record.exact = record.ids.includes(out.required);
    }
    out.requests.push(record); retry = res.status >= 500;
  } catch (e) {
    out.requests.push({ unreachable: true, kind: e.cause?.code ?? e.name, elapsedMs: Date.now() - start }); retry = true;
  }
  if (!retry) break;
  await new Promise(r => setTimeout(r, 1000));
}
const result = JSON.stringify(out, null, 2);
if (result.includes(key)) throw Error('Secret in output');
await writeFile(new URL('./provider-preflight-user.json', import.meta.url), result + '\n', {flag:'wx'});
console.log(result);
if (!out.requests.at(-1).exact) process.exitCode = 1;
