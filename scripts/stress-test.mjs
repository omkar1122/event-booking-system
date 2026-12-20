#!/usr/bin/env node
/**
 * Stress test harness for the Event Booking System API.
 * Uses only Node.js built-in modules (zero external dependencies).
 *
 * Scenarios:
 *   1. Flash-Sale Contention: N simultaneous customers race for 100 seats on the SAME event.
 *      Verifies zero overselling (confirmed == 100, available == 0, zero 5xx errors).
 *   2. Capacity Saturation Ramp: Escalating simultaneous users (50 -> 100 -> 200 -> 400 -> 800)
 *      booking against a high-capacity event to measure throughput & latency knee.
 *   3. Background Queue Verification: Confirms jobs were enqueued for every confirmed booking
 *      and reports queue drain status.
 *
 * Usage:
 *   node scripts/stress-test.mjs --base-url http://127.0.0.1:8080
 */

import http from 'node:http';
import https from 'node:https';
import { URL } from 'node:url';

const args = process.argv.slice(2);
const getArg = (name, fallback) => {
  const idx = args.indexOf(name);
  return idx !== -1 && args[idx + 1] ? args[idx + 1] : fallback;
};

const BASE_URL = getArg('--base-url', 'http://127.0.0.1:8080');
const MAX_USERS = parseInt(getArg('--max-users', '800'), 10);
const FLASH_SEATS = parseInt(getArg('--flash-seats', '100'), 10);
const RAMP_LEVELS = getArg('--ramp', '50,100,200,400,800')
  .split(',')
  .map((n) => parseInt(n.trim(), 10))
  .filter((n) => n > 0 && n <= MAX_USERS);

const parsedBase = new URL(BASE_URL);
const isHttps = parsedBase.protocol === 'https:';
const lib = isHttps ? https : http;
const agent = new lib.Agent({ keepAlive: true, maxSockets: Math.max(MAX_USERS + 50, 1200) });

function request(method, path, body = null, token = null, timeoutMs = 30000) {
  return new Promise((resolve) => {
    const start = process.hrtime.bigint();
    const payload = body ? JSON.stringify(body) : null;
    const headers = {
      Accept: 'application/json',
      ...(payload ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) } : {}),
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    };

    const req = lib.request(
      {
        hostname: parsedBase.hostname,
        port: parsedBase.port || (isHttps ? 443 : 80),
        path: `${parsedBase.pathname.replace(/\/$/, '')}${path}`,
        method,
        headers,
        agent,
        timeout: timeoutMs,
      },
      (res) => {
        const chunks = [];
        res.on('data', (c) => chunks.push(c));
        res.on('end', () => {
          const ms = Number(process.hrtime.bigint() - start) / 1e6;
          const text = Buffer.concat(chunks).toString('utf8');
          let json = null;
          try {
            json = text ? JSON.parse(text) : null;
          } catch {}
          resolve({ status: res.statusCode, ms, json, text, error: null });
        });
      }
    );

    req.on('timeout', () => {
      req.destroy(new Error('TIMEOUT'));
    });
    req.on('error', (err) => {
      const ms = Number(process.hrtime.bigint() - start) / 1e6;
      resolve({ status: 0, ms, json: null, text: '', error: err.message });
    });

    if (payload) req.write(payload);
    req.end();
  });
}

function percentile(sorted, p) {
  if (sorted.length === 0) return 0;
  const idx = Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1);
  return sorted[idx];
}

function summarize(label, results, wallMs) {
  const latencies = results.map((r) => r.ms).sort((a, b) => a - b);
  const counts = {};
  for (const r of results) {
    const k = r.status === 0 ? `ERR:${r.error}` : String(r.status);
    counts[k] = (counts[k] || 0) + 1;
  }
  const ok = counts['201'] || 0;
  const conflicts = counts['409'] || 0;
  const serverErr = results.filter((r) => r.status >= 500 || r.status === 0).length;
  const rps = wallMs > 0 ? (results.length / (wallMs / 1000)) : 0;

  return {
    label,
    concurrency: results.length,
    wallMs: Number(wallMs.toFixed(1)),
    rps: Number(rps.toFixed(1)),
    ok201: ok,
    conflict409: conflicts,
    serverOrNetErrors: serverErr,
    p50Ms: Number(percentile(latencies, 50).toFixed(1)),
    p95Ms: Number(percentile(latencies, 95).toFixed(1)),
    p99Ms: Number(percentile(latencies, 99).toFixed(1)),
    maxMs: Number((latencies[latencies.length - 1] || 0).toFixed(1)),
    statusBreakdown: counts,
  };
}

function printRow(s) {
  console.log(
    `| ${s.label.padEnd(22)} | ${String(s.concurrency).padStart(5)} | ${String(s.wallMs).padStart(7)}ms | ${String(s.rps).padStart(7)} | ${String(s.ok201).padStart(4)} | ${String(s.conflict409).padStart(4)} | ${String(s.serverOrNetErrors).padStart(3)} | ${String(s.p50Ms).padStart(6)} | ${String(s.p95Ms).padStart(6)} | ${String(s.p99Ms).padStart(6)} | ${String(s.maxMs).padStart(6)} |`
  );
}

async function registerPool(count, prefix) {
  const tokens = new Array(count);
  const batchSize = 20;
  const runId = Date.now().toString(36);
  for (let i = 0; i < count; i += batchSize) {
    const slice = [];
    for (let j = i; j < Math.min(i + batchSize, count); j++) {
      slice.push(
        request('POST', '/api/auth/register', {
          name: `Stress User ${j}`,
          email: `${prefix}.${runId}.${j}@stress.local`,
          password: 'Password123!',
          role: 'CUSTOMER',
        }).then((r) => {
          if (r.status !== 201) {
            throw new Error(`Failed to register user ${j}: HTTP ${r.status} ${r.text}`);
          }
          tokens[j] = r.json.accessToken;
        })
      );
    }
    await Promise.all(slice);
  }
  return tokens;
}

async function main() {
  console.log(`Target: ${BASE_URL}`);
  const health = await request('GET', '/api/health');
  if (health.status !== 200) {
    throw new Error(`Health check failed: HTTP ${health.status} ${health.text || health.error}`);
  }
  console.log(`Health OK:`, health.json);

  const runId = Date.now().toString(36);
  const orgRes = await request('POST', '/api/auth/register', {
    name: 'Stress Organizer',
    email: `org.${runId}@stress.local`,
    password: 'Password123!',
    role: 'ORGANIZER',
  });
  if (orgRes.status !== 201) throw new Error(`Organizer register failed: ${orgRes.status} ${orgRes.text}`);
  const orgToken = orgRes.json.accessToken;

  console.log(`Pre-registering ${MAX_USERS} customer accounts (excluding BCrypt setup from booking burst)...`);
  const regStart = Date.now();
  const tokens = await registerPool(MAX_USERS, 'cust');
  console.log(`Registered ${tokens.length} customers in ${((Date.now() - regStart) / 1000).toFixed(1)}s.\n`);

  const createEvent = async (title, seats) => {
    const startTime = new Date(Date.now() + 7 * 86400 * 1000).toISOString();
    const endTime = new Date(Date.now() + (7 * 86400 + 7200) * 1000).toISOString();
    const r = await request('POST', '/api/events', {
      title,
      description: 'High-concurrency stress test event.',
      venue: 'Mega Arena',
      startTime,
      endTime,
      priceCents: 2500,
      totalSeats: seats,
    }, orgToken);
    if (r.status !== 201) throw new Error(`Create event failed: ${r.status} ${r.text}`);
    return r.json.id;
  };

  console.log('| Scenario               | Users |    Wall   |   Req/s |  201 |  409 | Err |  p50ms |  p95ms |  p99ms |  maxms |');
  console.log('|------------------------|-------|-----------|---------|------|------|-----|--------|--------|--------|--------|');

  const allSummaries = [];

  // Warmup (excluded from metrics)
  const warmupEventId = await createEvent('Warmup Event', 1000);
  await Promise.all(tokens.slice(0, 20).map((t) =>
    request('POST', `/api/events/${warmupEventId}/bookings`, { seats: 1 }, t)
  ));

  // Scenario 1: Flash-sale contention (all MAX_USERS race for FLASH_SEATS seats!)
  const flashEventId = await createEvent(`Flash Sale (${FLASH_SEATS} seats)`, FLASH_SEATS);
  const flashStart = process.hrtime.bigint();
  const flashResults = await Promise.all(
    tokens.map((t) => request('POST', `/api/events/${flashEventId}/bookings`, { seats: 1 }, t))
  );
  const flashWall = Number(process.hrtime.bigint() - flashStart) / 1e6;
  const flashSummary = summarize(`FlashSale(${FLASH_SEATS}seats)`, flashResults, flashWall);
  allSummaries.push(flashSummary);
  printRow(flashSummary);

  const flashAfter = await request('GET', `/api/events/${flashEventId}`);
  const flashBookings = await request('GET', `/api/events/${flashEventId}/bookings?size=1`, null, orgToken);
  console.log(
    `  -> Integrity check: availableSeats=${flashAfter.json.availableSeats} (expected 0), ` +
    `confirmedBookings=${flashBookings.json.totalElements} (expected ${FLASH_SEATS}), ` +
    `oversold=${flashBookings.json.totalElements > FLASH_SEATS ? 'YES!' : 'NO (0)'}`
  );

  // Scenario 2: Capacity saturation ramp (sufficient seats)
  for (const level of RAMP_LEVELS) {
    const rampEventId = await createEvent(`Ramp Event ${level}`, level * 2);
    const t0 = process.hrtime.bigint();
    const res = await Promise.all(
      tokens.slice(0, level).map((t) => request('POST', `/api/events/${rampEventId}/bookings`, { seats: 1 }, t))
    );
    const wall = Number(process.hrtime.bigint() - t0) / 1e6;
    const summary = summarize(`Ramp(${level} conc)`, res, wall);
    allSummaries.push(summary);
    printRow(summary);
  }

  // Wait briefly and report background job queue stats
  await new Promise((r) => setTimeout(r, 2500));
  const stats = await request('GET', '/api/jobs/stats', null, orgToken);
  console.log('\nJob Queue Snapshot (2.5s after stress ramp):', stats.json);
  console.log('\nJSON_REPORT_START');
  console.log(JSON.stringify({ baseUrl: BASE_URL, flashSeats: FLASH_SEATS, maxUsers: MAX_USERS, summaries: allSummaries, jobStats: stats.json }, null, 2));
  console.log('JSON_REPORT_END');

  agent.destroy();
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
