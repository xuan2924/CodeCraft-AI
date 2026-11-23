import { spawnSync } from 'node:child_process';
import { mkdir, readFile, readdir, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { root, command, windows } from '../process.mjs';

// Disposable host JVM, real PG and Go. Never pass the live credential as a Docker env, CLI arg or JVM property.
export async function interviewEvidence({ values, composeArgs, composeEnv, key }) {
  // Never reuse the original stage2 archive or replace a partly recorded paid run.
  const rel = process.env.INTERVIEW_OUT_REL ?? '';
  if (!/^docs\/experiments\/stage[3-9][a-z0-9-]*\/live$/.test(rel)) throw Error('Select a fresh registered live evidence directory');
  const dir = join(root, rel);
  await mkdir(dir);
  const cwd = join(root, 'backend/server');
  const [exe, args] = command(windows ? 'mvnw.cmd' : './mvnw', ['-B','-ntp','-Dit.test=InterviewEvidenceIT#registeredSuite','failsafe:integration-test','failsafe:verify'], cwd);
  const env = { ...process.env, DeepSeek: key, INTERVIEW_RUN: 'registered', COPILOT_WORKSPACE_IT_RUN: 'disposable', INTERVIEW_OUT: dir,
    INTERVIEW_PUBLIC: join(root,'problems/sliding-window-rate-limiter/1.0.0'), COPILOT_FAMILY_DEADLINE:'5m',
    SPRING_DATASOURCE_URL:`jdbc:postgresql://127.0.0.1:${values.POSTGRES_PORT}/workspace_boundary`, SPRING_DATASOURCE_USERNAME:values.POSTGRES_USER, SPRING_DATASOURCE_PASSWORD:values.POSTGRES_PASSWORD,
    BOOTSTRAP_ADMIN_USERNAME:values.BOOTSTRAP_ADMIN_USERNAME, BOOTSTRAP_ADMIN_PASSWORD:values.BOOTSTRAP_ADMIN_PASSWORD, IDENTITY_FINGERPRINT_KEY:values.IDENTITY_FINGERPRINT_KEY,
    SANDBOX_HOST:'127.0.0.1', SANDBOX_PORT:values.SANDBOX_PORT,SANDBOX_RPC_KEY:values.SANDBOX_RPC_KEY, PROBLEM_PUBLICATION_FILE:values.PROBLEM_PUBLICATION_FILE };
  const r = spawnSync(exe,args,{cwd,env,windowsVerbatimArguments:windows&&exe==='cmd.exe',encoding:'utf8',maxBuffer:32*1024*1024,timeout:2100000});
  const raw=(r.stdout??'')+'\n'+(r.stderr??'');
  const leaks = [key,Buffer.from(key).toString('hex'),Buffer.from(key).toString('base64')];
  const contains = b => leaks.some(s=>b.includes(s));
  const dump=spawnSync('docker',[...composeArgs,'exec','-T','postgres','pg_dump','-U',values.POSTGRES_USER,'--data-only','workspace_boundary'],{env:composeEnv,maxBuffer:128*1024*1024,timeout:90000});
  const dbChecked=dump.status===0, dbLeak=dbChecked&&contains(dump.stdout);
  // Failsafe XML may contain system properties. Never publish it. Scan actual artifacts, not just a rollup.
  let artifactLeak=contains(raw);
  async function scan(path){for(const e of await readdir(path,{withFileTypes:true})){const f=join(path,e.name);if(e.isDirectory())await scan(f);else if(e.isFile()&&contains(await readFile(f))){await writeFile(f,'Sensitive artifact removed.\n');artifactLeak=true;}}}
  await scan(dir); await scan(join(cwd,'target/failsafe-reports'));
  const ok=dbChecked&&!dbLeak&&!artifactLeak;
  await writeFile(join(dir,'privacy.json'),JSON.stringify({dbChecked,dbLeak:dbChecked?dbLeak:null,artifactLeak,mavenExit:r.status})+'\n');
  if(!ok)throw Error('Live privacy/DB audit failed (no values emitted)');
  await writeFile(join(dir,'maven.txt'),raw);
  if(r.status!==0)throw Error('Interview evidence suite stopped; see safe experiment log');
}
