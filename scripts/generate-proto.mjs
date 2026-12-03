#!/usr/bin/env node
import { spawnSync } from 'node:child_process';
import { resolve } from 'node:path';

const root = resolve(import.meta.dirname, '..');
const protoc = process.env.PROTOC || 'protoc';
const args = [
  '-I', 'backend/proto',
  '--go_out=backend/sandbox/internal/gen',
  '--go_opt=paths=source_relative',
  '--go-grpc_out=backend/sandbox/internal/gen',
  '--go-grpc_opt=paths=source_relative',
  'backend/proto/sandbox.proto',
];
console.log('[generate-proto] Generating Go gRPC bindings from backend/proto/sandbox.proto...');
const res = spawnSync(protoc, args, {
  cwd: root,
  stdio: 'inherit',
});
if (res.status !== 0) {
  console.error('[generate-proto] Failed. Set PROTOC or ensure protoc, protoc-gen-go, and protoc-gen-go-grpc are on PATH.');
  process.exit(res.status ?? 1);
}
console.log('[generate-proto] Done. Java stubs regenerate automatically during `mvn compile`.');
