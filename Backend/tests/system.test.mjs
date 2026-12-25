import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import WebSocket from 'ws';
import { loadConfig } from '../src/config.js';
import { AuthService } from '../src/auth/authService.js';
import { verifyJwt } from '../src/auth/jwt.js';
import { PreferencesService } from '../src/preferences/preferencesService.js';
import { FCM_ALERT_AAD, FcmService } from '../src/push/fcmService.js';
import { createBackendApp } from '../src/server.js';
import {
  buildApiAad,
  buildMqttAad,
  buildWsAad,
  decryptEnvelope,
  encryptEnvelope,
} from '../src/crypto/envelope.js';

function makeTestConfig(overrides = {}) {
  return loadConfig({
    NODE_ENV: 'test',
    ADMIN_USERNAME: 'admin',
    ADMIN_PASSWORD: 'TestPassword!99',
    MQTT_DEVICE_ID: 'pc-01',
    MQTT_TOPIC_PREFIX: 'pc',
    MQTT_APP_KEY_HEX: '11'.repeat(32),
    APP_PAYLOAD_KEY_HEX: '22'.repeat(32),
    MQTT_KEY_ID: 'm1',
    APP_KEY_ID: 'a1',
    COMMAND_COOLDOWN_MS: '1000',
    COMMAND_ACK_TIMEOUT_MS: '2000',
    LOGIN_MAX_ATTEMPTS: '3',
    LOGIN_LOCKOUT_MS: '60000',
    ...overrides,
  });
}

function nonce() {
  return crypto.randomBytes(12).toString('hex');
}

test('AES-256-GCM envelope encrypt/decrypt and tamper rejection', () => {
  const key = Buffer.from('11'.repeat(32), 'hex');
  const wrongKey = Buffer.from('33'.repeat(32), 'hex');
  const topic = 'pc/pc-01/cmd';
  const payload = { cmdId: 'c_123', action: 'POWER_PULSE', durationMs: 600 };

  const env = encryptEnvelope({
    payload,
    key,
    keyId: 'm1',
    aad: buildMqttAad('c2d', topic),
  });

  const dec = decryptEnvelope({
    envelope: env,
    key,
    expectedKeyId: 'm1',
    aad: buildMqttAad('c2d', topic),
  });
  assert.deepEqual(dec, payload);

  // Wrong key must fail
  assert.throws(() =>
    decryptEnvelope({ envelope: env, key: wrongKey, expectedKeyId: 'm1', aad: buildMqttAad('c2d', topic) })
  );

  // Swapping topic (AAD mismatch) must fail
  assert.throws(() =>
    decryptEnvelope({ envelope: env, key, expectedKeyId: 'm1', aad: buildMqttAad('c2d', 'pc/pc-01/ack') })
  );

  // Swapping direction (AAD mismatch) must fail
  assert.throws(() =>
    decryptEnvelope({ envelope: env, key, expectedKeyId: 'm1', aad: buildMqttAad('d2c', topic) })
  );

  // Tampering auth tag must fail
  const badTag = Buffer.from(env.tag, 'base64');
  badTag[0] ^= 0xff;
  assert.throws(() =>
    decryptEnvelope({
      envelope: { ...env, tag: badTag.toString('base64') },
      key,
      expectedKeyId: 'm1',
      aad: buildMqttAad('c2d', topic),
    })
  );
});

test('Full encrypted REST + WS + exactly-once idempotent power pulse flow', async () => {
  const config = makeTestConfig();
  const published = [];
  const fakeMqttBridge = { brokerConnected: true, start() {}, async stop() {} };

  const { server, deviceService, wsServer } = createBackendApp(config, {
    mqttBridge: fakeMqttBridge,
    logger: { log() {}, warn() {}, error() {} },
    publishCommand: async (cmd) => {
      published.push(cmd);
    },
  });

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}`;
  const wsUrl = `ws://127.0.0.1:${port}/ws`;

  async function apiPost(path, body, key, keyId, token) {
    const env = encryptEnvelope({
      payload: { ...body, ts: Date.now(), nonce: nonce() },
      key,
      keyId,
      aad: buildApiAad('c2s', 'POST', path),
    });
    const res = await fetch(`${baseUrl}${path}`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
      },
      body: JSON.stringify(env),
    });
    const json = await res.json();
    const dec = decryptEnvelope({
      envelope: json,
      key,
      expectedKeyId: keyId,
      aad: buildApiAad('s2c', 'POST', path),
    });
    return { status: res.status, data: dec };
  }

  async function apiGet(path, key, keyId, token) {
    const env = encryptEnvelope({
      payload: { ts: Date.now(), nonce: nonce() },
      key,
      keyId,
      aad: buildApiAad('c2s', 'GET', path),
    });
    const res = await fetch(`${baseUrl}${path}`, {
      method: 'GET',
      headers: {
        Authorization: `Bearer ${token}`,
        'X-Enc-Envelope': JSON.stringify(env),
      },
    });
    const json = await res.json();
    const dec = decryptEnvelope({
      envelope: json,
      key,
      expectedKeyId: keyId,
      aad: buildApiAad('s2c', 'GET', path),
    });
    return { status: res.status, data: dec };
  }

  try {
    // 1. Health endpoint
    const health = await fetch(`${baseUrl}/api/health`).then((r) => r.json());
    assert.equal(health.status, 'ok');
    assert.equal(health.encryption, 'aes-256-gcm-v1');

    // 2. Plaintext login body must be rejected
    const plainRes = await fetch(`${baseUrl}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username: 'admin', password: 'TestPassword!99' }),
    });
    assert.equal(plainRes.status, 400);

    // 3. Wrong password returns 401 encrypted
    const badLogin = await apiPost(
      '/api/auth/login',
      { username: 'admin', password: 'wrong' },
      config.crypto.appKey,
      config.crypto.appKeyId
    );
    assert.equal(badLogin.status, 401);
    assert.equal(badLogin.data.error, 'INVALID_CREDENTIALS');

    // 4. Valid login returns token + per-session AES-256 key
    const login = await apiPost(
      '/api/auth/login',
      { username: 'admin', password: 'TestPassword!99' },
      config.crypto.appKey,
      config.crypto.appKeyId
    );
    assert.equal(login.status, 200);
    const { token, sessionId, sessionKeyHex } = login.data;
    const sessionKey = Buffer.from(sessionKeyHex, 'hex');
    assert.equal(sessionKey.length, 32);

    // 5. Connect encrypted WebSocket
    const wsMessages = [];
    const ws = new WebSocket(wsUrl);
    await new Promise((resolve, reject) => {
      ws.once('open', () => {
        const authEnv = encryptEnvelope({
          payload: { type: 'auth', token, ts: Date.now(), nonce: nonce() },
          key: config.crypto.appKey,
          keyId: config.crypto.appKeyId,
          aad: buildWsAad('c2s', 'auth'),
        });
        ws.send(JSON.stringify(authEnv));
      });
      ws.on('message', (raw) => {
        const dec = decryptEnvelope({
          envelope: JSON.parse(raw.toString('utf8')),
          key: sessionKey,
          expectedKeyId: sessionId,
          aad: buildWsAad('s2c', 'msg'),
        });
        wsMessages.push(dec);
        if (dec.type === 'auth_ok') resolve();
      });
      ws.once('error', reject);
    });

    assert.equal(wsMessages[0].state.online, false);

    // 6. Triggering while offline must fail with 503
    const offlineTrigger = await apiPost(
      '/api/device/power',
      { idempotencyKey: 'click-offline-001', durationMs: 600 },
      sessionKey,
      sessionId,
      token
    );
    assert.equal(offlineTrigger.status, 503);
    assert.equal(offlineTrigger.data.error, 'DEVICE_OFFLINE');
    assert.equal(published.length, 0);

    // 7. Device comes online & sends LDR telemetry
    deviceService.handleDeviceStatus({ event: 'online', bootId: 'boot_aaa111', ntpSynced: true });
    deviceService.handleDeviceTelemetry({
      bootId: 'boot_aaa111',
      pcState: 'ON',
      ldrRaw: 780,
      ldrOnThreshold: 650,
      ldrOffThreshold: 450,
      relayActive: false,
      ntpSynced: true,
      rssi: -58,
      uptimeSec: 120,
      freeHeap: 32000,
    });

    const stateRes = await apiGet('/api/device/state', sessionKey, sessionId, token);
    assert.equal(stateRes.status, 200);
    assert.equal(stateRes.data.state.online, true);
    assert.equal(stateRes.data.state.pcState, 'ON');
    assert.equal(stateRes.data.state.ldrRaw, 780);

    // 8. Replay of an identical power click idempotencyKey must publish EXACTLY ONCE
    const p1 = await apiPost(
      '/api/device/power',
      { idempotencyKey: 'click-once-0001', durationMs: 999 }, // clamped to 700
      sessionKey,
      sessionId,
      token
    );
    assert.equal(p1.status, 202);
    assert.equal(p1.data.deduplicated, false);
    assert.equal(published.length, 1);
    assert.equal(published[0].durationMs, 700);
    assert.equal(published[0].bootId, 'boot_aaa111');

    const p1Retry = await apiPost(
      '/api/device/power',
      { idempotencyKey: 'click-once-0001', durationMs: 600 },
      sessionKey,
      sessionId,
      token
    );
    assert.equal(p1Retry.status, 200);
    assert.equal(p1Retry.data.deduplicated, true);
    assert.equal(published.length, 1); // STILL 1!

    // 9. Second distinct click while pulse in progress must return 409
    const p2 = await apiPost(
      '/api/device/power',
      { idempotencyKey: 'click-second-002', durationMs: 500 },
      sessionKey,
      sessionId,
      token
    );
    assert.equal(p2.status, 409);
    assert.equal(published.length, 1);

    // 10. Delayed stale LWT from old bootId must NOT mark new device offline
    deviceService.handleDeviceStatus({ event: 'offline', bootId: 'boot_old999', reason: 'lwt' });
    assert.equal(deviceService.getSnapshot().online, true);

    // 11. Device ACKs start + completion
    deviceService.handleDeviceAck({ cmdId: published[0].cmdId, status: 'started' });
    deviceService.handleDeviceAck({ cmdId: published[0].cmdId, status: 'completed' });
    assert.equal(deviceService.getSnapshot().commandInProgress, false);
    assert.equal(deviceService.getSnapshot().lastCommand.status, 'completed');

    // 12. Logout revokes session
    const logoutRes = await apiPost('/api/auth/logout', {}, sessionKey, sessionId, token);
    assert.equal(logoutRes.status, 200);

    const afterLogout = await fetch(`${baseUrl}/api/device/state`, {
      headers: { Authorization: `Bearer ${token}` },
    });
    assert.equal(afterLogout.status, 401);

    // Verify WS received real-time events
    assert.ok(wsMessages.some((m) => m.type === 'device_state' && m.state?.pcState === 'ON'));
    assert.ok(wsMessages.some((m) => m.type === 'command_update' && m.command?.status === 'completed'));

    ws.close();
  } finally {
    deviceService.shutdown();
    await wsServer.stop();
    await new Promise((resolve) => server.close(() => resolve()));
  }
});

test('FcmService encrypts high-priority data alerts, caches OAuth2 token, filters prefs, and prunes stale tokens', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fcm-test-'));
  const saPath = path.join(tmpDir, 'sa.json');
  const tokensPath = path.join(tmpDir, 'push-tokens.json');
  const { privateKey } = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
  fs.writeFileSync(
    saPath,
    JSON.stringify({
      project_id: 'demo-power-ctrl',
      client_email: 'fcm-bot@demo-power-ctrl.iam.gserviceaccount.com',
      private_key: privateKey.export({ type: 'pkcs8', format: 'pem' }),
      token_uri: 'https://oauth2.googleapis.com/token',
    })
  );

  const calls = [];
  let oauthCalls = 0;
  const mockFetch = async (url, init) => {
    calls.push({ url, init });
    if (url.includes('oauth2.googleapis.com')) {
      oauthCalls += 1;
      return new Response(JSON.stringify({ access_token: 'tok-abc', expires_in: 3600 }), { status: 200 });
    }
    const parsed = JSON.parse(init.body);
    if (parsed.message.token === 'stale-token-0123456789abcdef') {
      return new Response(JSON.stringify({ error: { status: 'NOT_FOUND', message: 'UNREGISTERED' } }), { status: 404 });
    }
    return new Response(JSON.stringify({ name: 'projects/demo-power-ctrl/messages/1' }), { status: 200 });
  };

  try {
    const config = makeTestConfig({
      FCM_SERVICE_ACCOUNT_PATH: saPath,
      PUSH_TOKENS_STORE_PATH: tokensPath,
    });
    const prefs = new PreferencesService(config);
    const fcm = new FcmService(config, prefs, { log() {}, warn() {} }, { fetchImpl: mockFetch });
    assert.equal(fcm.isEnabled(), true);

    assert.equal(fcm.registerToken('admin', 'short').ok, false);
    assert.equal(fcm.registerToken('admin', 'valid-token-0123456789abcdef').ok, true);
    assert.equal(fcm.registerToken('admin', 'stale-token-0123456789abcdef').ok, true);

    // Master alerts OFF -> real alert must NOT send
    const realAlert = { id: 'u_1', event: 'POWER_OUTAGE', label: 'Outage', detail: 'Lost power', simulated: false, ts: Date.now() };
    const skipped = await fcm.sendUpsAlert(realAlert);
    assert.equal(skipped.sent, 0);
    assert.equal(oauthCalls, 0);

    // Turn alerts ON -> sends high-priority encrypted data payload & prunes stale token
    prefs.update('admin', { upsAlertsEnabled: true, alertPowerOutageEnabled: true });
    const sent = await fcm.sendUpsAlert(realAlert);
    assert.equal(sent.sent, 1);
    assert.equal(oauthCalls, 1);
    assert.deepEqual(fcm.getTokens('admin'), ['valid-token-0123456789abcdef']);

    const fcmCall = calls.find((c) => c.url.includes('fcm.googleapis.com'));
    const body = JSON.parse(fcmCall.init.body);
    assert.equal(body.message.android.priority, 'HIGH');
    assert.equal(body.message.notification, undefined);
    const dec = decryptEnvelope({
      envelope: JSON.parse(body.message.data.env),
      key: config.crypto.appKey,
      expectedKeyId: config.crypto.appKeyId,
      aad: FCM_ALERT_AAD,
    });
    assert.equal(dec.type, 'ups_alert');
    assert.equal(dec.alert.event, 'POWER_OUTAGE');

    // Second alert reuses cached OAuth2 token
    const simAlert = { id: 'u_2', event: 'BATTERY_LOW', label: 'Low Batt', detail: 'Test', simulated: true, username: 'admin', ts: Date.now() };
    const sent2 = await fcm.sendUpsAlert(simAlert);
    assert.equal(sent2.sent, 1);
    assert.equal(oauthCalls, 1);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('Hotspot remote control endpoint supports ENABLE_AP/RESET_AP/DISABLE_AP and telemetry', async () => {
  const config = makeTestConfig({ COMMAND_ACK_TIMEOUT_MS: '2000' });
  const published = [];
  const fakeMqttBridge = { brokerConnected: true, start() {}, async stop() {} };
  const { server, deviceService, wsServer } = createBackendApp(config, {
    mqttBridge: fakeMqttBridge,
    logger: { log() {}, warn() {}, error() {} },
    publishCommand: async (cmd) => {
      published.push(cmd);
    },
  });

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}`;

  async function apiPost(route, body, key, keyId, token) {
    const env = encryptEnvelope({
      payload: { ...body, ts: Date.now(), nonce: nonce() },
      key,
      keyId,
      aad: buildApiAad('c2s', 'POST', route),
    });
    const res = await fetch(`${baseUrl}${route}`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
      },
      body: JSON.stringify(env),
    });
    const dec = decryptEnvelope({
      envelope: await res.json(),
      key,
      expectedKeyId: keyId,
      aad: buildApiAad('s2c', 'POST', route),
    });
    return { status: res.status, data: dec };
  }

  try {
    const login = await apiPost(
      '/api/auth/login',
      { username: 'admin', password: 'TestPassword!99' },
      config.crypto.appKey,
      config.crypto.appKeyId
    );
    const { token, sessionId, sessionKeyHex } = login.data;
    const sessionKey = Buffer.from(sessionKeyHex, 'hex');

    deviceService.handleDeviceTelemetry({
      bootId: 'boot_ap_01',
      pcState: 'OFF',
      ldrRaw: 50,
      relayActive: false,
      ntpSynced: true,
      apActive: true,
      apSec: 540,
      rssi: -52,
      uptimeSec: 120,
      freeHeap: 20500,
    });
    assert.equal(deviceService.getSnapshot().apActive, true);
    assert.equal(deviceService.getSnapshot().apSec, 540);

    const bad = await apiPost(
      '/api/device/hotspot',
      { idempotencyKey: 'ap-bad-0001', action: 'DROP_TABLES' },
      sessionKey,
      sessionId,
      token
    );
    assert.equal(bad.status, 400);

    const enable = await apiPost(
      '/api/device/hotspot',
      { idempotencyKey: 'ap-enable-0001', action: 'ENABLE_AP' },
      sessionKey,
      sessionId,
      token
    );
    assert.equal(enable.status, 202);
    assert.equal(published.length, 1);
    assert.equal(published[0].action, 'ENABLE_AP');
    // Must not block relay power button mutex.
    assert.equal(deviceService.getSnapshot().commandInProgress, false);

    const dup = await apiPost(
      '/api/device/hotspot',
      { idempotencyKey: 'ap-enable-0001', action: 'ENABLE_AP' },
      sessionKey,
      sessionId,
      token
    );
    assert.equal(dup.status, 200);
    assert.equal(dup.data.deduplicated, true);
    assert.equal(published.length, 1);

    const reset = await apiPost(
      '/api/device/hotspot',
      { idempotencyKey: 'ap-reset-0001', action: 'RESET_AP' },
      sessionKey,
      sessionId,
      token
    );
    assert.equal(reset.status, 202);
    assert.equal(published[1].action, 'RESET_AP');

    deviceService.handleDeviceAck({ cmdId: published[0].cmdId, status: 'completed' });
    deviceService.handleDeviceAck({ cmdId: published[1].cmdId, status: 'completed' });
  } finally {
    deviceService.shutdown();
    await wsServer.stop();
    await new Promise((resolve) => server.close(() => resolve()));
  }
});


test('FcmService encrypts high-priority data alerts, caches OAuth2 token, filters prefs, and prunes stale tokens', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fcm-test-'));
  const saPath = path.join(tmpDir, 'sa.json');
  const tokensPath = path.join(tmpDir, 'push-tokens.json');
  const { privateKey } = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
  fs.writeFileSync(
    saPath,
    JSON.stringify({
      project_id: 'demo-power-ctrl',
      client_email: 'fcm-bot@demo-power-ctrl.iam.gserviceaccount.com',
      private_key: privateKey.export({ type: 'pkcs8', format: 'pem' }),
      token_uri: 'https://oauth2.googleapis.com/token',
    })
  );

  const calls = [];
  let oauthCalls = 0;
  const mockFetch = async (url, init) => {
    calls.push({ url, init });
    if (url.includes('oauth2.googleapis.com')) {
      oauthCalls += 1;
      return new Response(JSON.stringify({ access_token: 'tok-abc', expires_in: 3600 }), { status: 200 });
    }
    const parsed = JSON.parse(init.body);
    if (parsed.message.token === 'stale-token-0123456789abcdef') {
      return new Response(JSON.stringify({ error: { status: 'NOT_FOUND', message: 'UNREGISTERED' } }), { status: 404 });
    }
    return new Response(JSON.stringify({ name: 'projects/demo-power-ctrl/messages/1' }), { status: 200 });
  };

  try {
    const config = makeTestConfig({
      FCM_SERVICE_ACCOUNT_PATH: saPath,
      PUSH_TOKENS_STORE_PATH: tokensPath,
    });
    const prefs = new PreferencesService(config);
    const fcm = new FcmService(config, prefs, { log() {}, warn() {} }, { fetchImpl: mockFetch });
    assert.equal(fcm.isEnabled(), true);

    assert.equal(fcm.registerToken('admin', 'short').ok, false);
    assert.equal(fcm.registerToken('admin', 'valid-token-0123456789abcdef').ok, true);
    assert.equal(fcm.registerToken('admin', 'stale-token-0123456789abcdef').ok, true);

    // Master alerts OFF -> real alert must NOT send
    const realAlert = { id: 'u_1', event: 'POWER_OUTAGE', label: 'Outage', detail: 'Lost power', simulated: false, ts: Date.now() };
    const skipped = await fcm.sendUpsAlert(realAlert);
    assert.equal(skipped.sent, 0);
    assert.equal(oauthCalls, 0);

    // Turn alerts ON -> sends high-priority encrypted data payload & prunes stale token
    prefs.update('admin', { upsAlertsEnabled: true, alertPowerOutageEnabled: true });
    const sent = await fcm.sendUpsAlert(realAlert);
    assert.equal(sent.sent, 1);
    assert.equal(oauthCalls, 1);
    assert.deepEqual(fcm.getTokens('admin'), ['valid-token-0123456789abcdef']);

    const fcmCall = calls.find((c) => c.url.includes('fcm.googleapis.com'));
    const body = JSON.parse(fcmCall.init.body);
    assert.equal(body.message.android.priority, 'HIGH');
    assert.equal(body.message.notification, undefined);
    const dec = decryptEnvelope({
      envelope: JSON.parse(body.message.data.env),
      key: config.crypto.appKey,
      expectedKeyId: config.crypto.appKeyId,
      aad: FCM_ALERT_AAD,
    });
    assert.equal(dec.type, 'ups_alert');
    assert.equal(dec.alert.event, 'POWER_OUTAGE');

    // Second alert reuses cached OAuth2 token
    const simAlert = { id: 'u_2', event: 'BATTERY_LOW', label: 'Low Batt', detail: 'Test', simulated: true, username: 'admin', ts: Date.now() };
    const sent2 = await fcm.sendUpsAlert(simAlert);
    assert.equal(sent2.sent, 1);
    assert.equal(oauthCalls, 1);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('Restart endpoint shares relay mutex, clamps 500-700 ms, and UPS alerts/simulate enforce toggle & grace window', async () => {
  const config = makeTestConfig({ COMMAND_ACK_TIMEOUT_MS: '2000' });
  const published = [];
  const fakeMqttBridge = { brokerConnected: true, start() {}, async stop() {} };
  const { server, deviceService, wsServer } = createBackendApp(config, {
    mqttBridge: fakeMqttBridge,
    logger: { log() {}, warn() {}, error() {} },
    publishCommand: async (cmd) => {
      published.push(cmd);
    },
  });

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}`;

  async function apiReq(method, route, body, key, keyId, token) {
    const env = encryptEnvelope({
      payload: { ...body, ts: Date.now(), nonce: nonce() },
      key,
      keyId,
      aad: buildApiAad('c2s', method, route),
    });
    const res = await fetch(`${baseUrl}${route}`, {
      method,
      headers: {
        'Content-Type': 'application/json',
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
      },
      body: JSON.stringify(env),
    });
    const dec = decryptEnvelope({
      envelope: await res.json(),
      key,
      expectedKeyId: keyId,
      aad: buildApiAad('s2c', method, route),
    });
    return { status: res.status, data: dec };
  }

  let ws;
  try {
    const login = await apiReq(
      'POST',
      '/api/auth/login',
      { username: 'admin', password: 'TestPassword!99' },
      config.crypto.appKey,
      config.crypto.appKeyId
    );
    const { token, sessionId, sessionKeyHex } = login.data;
    const sessionKey = Buffer.from(sessionKeyHex, 'hex');

    // Collect encrypted WS frames.
    const alerts = [];
    ws = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await new Promise((resolve, reject) => {
      ws.once('open', resolve);
      ws.once('error', reject);
    });
    ws.on('message', (raw) => {
      const env = JSON.parse(raw.toString('utf8'));
      try {
        const msg = decryptEnvelope({
          envelope: env,
          key: sessionKey,
          expectedKeyId: sessionId,
          aad: buildWsAad('s2c', 'msg'),
        });
        if (msg.type === 'ups_alert') alerts.push(msg.alert);
      } catch {}
    });
    ws.send(
      JSON.stringify(
        encryptEnvelope({
          payload: { type: 'auth', token, ts: Date.now(), nonce: nonce() },
          key: config.crypto.appKey,
          keyId: config.crypto.appKeyId,
          aad: buildWsAad('c2s', 'auth'),
        })
      )
    );
    await new Promise((r) => setTimeout(r, 80));

    // Toggle UPS alerts ON and persist restartDurationMs.
    const prefRes = await apiReq(
      'PUT',
      '/api/preferences',
      { restartDurationMs: 700, upsAlertsEnabled: true },
      sessionKey,
      sessionId,
      token
    );
    assert.equal(prefRes.status, 200);
    assert.equal(prefRes.data.preferences.restartDurationMs, 700);
    assert.equal(prefRes.data.preferences.upsAlertsEnabled, true);

    // Device comes ON -> simulate unexpected ON -> OFF triggers PC_OFF WS alert.
    deviceService.handleDeviceTelemetry({
      bootId: 'boot_rst_01',
      pcState: 'ON',
      ldrRaw: 900,
      relayActive: false,
      ntpSynced: true,
    });
    deviceService.handleDeviceTelemetry({
      bootId: 'boot_rst_01',
      pcState: 'OFF',
      ldrRaw: 40,
      relayActive: false,
      ntpSynced: true,
    });
    await new Promise((r) => setTimeout(r, 80));
    assert.equal(alerts.length, 1);
    assert.equal(alerts[0].event, 'PC_OFF');

    // RESTART clamps duration to 700 ms and shares relay mutex with POWER_PULSE.
    const rst = await apiReq(
      'POST',
      '/api/device/restart',
      { idempotencyKey: 'rst-key-0001', durationMs: 9999 },
      sessionKey,
      sessionId,
      token
    );
    assert.equal(rst.status, 202);
    assert.equal(published[0].action, 'RESTART');
    assert.equal(published[0].durationMs, 700);

    const blockedPower = await apiReq(
      'POST',
      '/api/device/power',
      { idempotencyKey: 'pwr-blocked-0001', durationMs: 600 },
      sessionKey,
      sessionId,
      token
    );
    assert.equal(blockedPower.status, 409);

    deviceService.handleDeviceAck({ cmdId: published[0].cmdId, status: 'completed' });

    // Manual RESTART activated the 2-minute PC_OFF grace window -> no second PC_OFF alert.
    deviceService.handleDeviceTelemetry({
      bootId: 'boot_rst_01',
      pcState: 'ON',
      ldrRaw: 900,
      relayActive: false,
      ntpSynced: true,
    });
    deviceService.handleDeviceTelemetry({
      bootId: 'boot_rst_01',
      pcState: 'OFF',
      ldrRaw: 40,
      relayActive: false,
      ntpSynced: true,
    });
    await new Promise((r) => setTimeout(r, 80));
    assert.equal(alerts.length, 1);

    // Explicit simulate endpoint fires POWER_OUTAGE & BATTERY_LOW immediately.
    const simOutage = await apiReq(
      'POST',
      '/api/device/ups/simulate',
      { event: 'POWER_OUTAGE' },
      sessionKey,
      sessionId,
      token
    );
    assert.equal(simOutage.status, 200);
    assert.equal(simOutage.data.alert.event, 'POWER_OUTAGE');
    await new Promise((r) => setTimeout(r, 80));
    assert.equal(alerts.some((a) => a.event === 'POWER_OUTAGE' && a.simulated), true);

    // Controller telemetry AUTO_SHUTDOWN tracks countdown and suppresses false PC_OFF alarm.
    deviceService.pcOffSuppressUntil = 0;
    deviceService.handleDeviceTelemetry({
      bootId: 'boot_rst_01',
      pcState: 'ON',
      ldrRaw: 900,
      relayActive: false,
      ntpSynced: true,
      autoShutdownSec: 120,
    });
    assert.equal(deviceService.getSnapshot().autoShutdownSec, 120);
    deviceService.handleDeviceTelemetry({
      bootId: 'boot_rst_01',
      pcState: 'OFF',
      ldrRaw: 40,
      relayActive: false,
      ntpSynced: true,
      autoShutdownSec: 0,
      upsEvent: 'AUTO_SHUTDOWN',
    });
    await new Promise((r) => setTimeout(r, 80));
    assert.equal(alerts.filter((a) => a.event === 'PC_OFF').length, 1);

    // Turning alertPowerOutageEnabled OFF suppresses non-simulated POWER_OUTAGE WS alert
    // and toggling autoShutdownOnLowBattery emits SET_AUTO_SHUTDOWN to Controller.
    const filterPref = await apiReq(
      'PUT',
      '/api/preferences',
      { alertPowerOutageEnabled: false, autoShutdownOnLowBattery: false },
      sessionKey,
      sessionId,
      token
    );
    assert.equal(filterPref.status, 200);
    assert.equal(filterPref.data.preferences.alertPowerOutageEnabled, false);
    assert.equal(filterPref.data.preferences.autoShutdownOnLowBattery, false);
    assert.equal(published.some((c) => c.action === 'SET_AUTO_SHUTDOWN' && c.enabled === false), true);

    const beforeOutageCount = alerts.filter((a) => a.event === 'POWER_OUTAGE' && !a.simulated).length;
    deviceService.emitUpsAlert('POWER_OUTAGE', { pulseMs: 10000 });
    await new Promise((r) => setTimeout(r, 80));
    assert.equal(alerts.filter((a) => a.event === 'POWER_OUTAGE' && !a.simulated).length, beforeOutageCount);

    deviceService.emitUpsAlert('BATTERY_LOW', { pulseMs: 2000 });
    await new Promise((r) => setTimeout(r, 80));
    assert.equal(alerts.some((a) => a.event === 'BATTERY_LOW' && !a.simulated), true);
  } finally {
    ws?.close();
    deviceService.shutdown();
    await wsServer.stop();
    await new Promise((resolve) => server.close(() => resolve()));
  }
});


test('FcmService encrypts high-priority data alerts, caches OAuth2 token, filters prefs, and prunes stale tokens', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fcm-test-'));
  const saPath = path.join(tmpDir, 'sa.json');
  const tokensPath = path.join(tmpDir, 'push-tokens.json');
  const { privateKey } = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
  fs.writeFileSync(
    saPath,
    JSON.stringify({
      project_id: 'demo-power-ctrl',
      client_email: 'fcm-bot@demo-power-ctrl.iam.gserviceaccount.com',
      private_key: privateKey.export({ type: 'pkcs8', format: 'pem' }),
      token_uri: 'https://oauth2.googleapis.com/token',
    })
  );

  const calls = [];
  let oauthCalls = 0;
  const mockFetch = async (url, init) => {
    calls.push({ url, init });
    if (url.includes('oauth2.googleapis.com')) {
      oauthCalls += 1;
      return new Response(JSON.stringify({ access_token: 'tok-abc', expires_in: 3600 }), { status: 200 });
    }
    const parsed = JSON.parse(init.body);
    if (parsed.message.token === 'stale-token-0123456789abcdef') {
      return new Response(JSON.stringify({ error: { status: 'NOT_FOUND', message: 'UNREGISTERED' } }), { status: 404 });
    }
    return new Response(JSON.stringify({ name: 'projects/demo-power-ctrl/messages/1' }), { status: 200 });
  };

  try {
    const config = makeTestConfig({
      FCM_SERVICE_ACCOUNT_PATH: saPath,
      PUSH_TOKENS_STORE_PATH: tokensPath,
    });
    const prefs = new PreferencesService(config);
    const fcm = new FcmService(config, prefs, { log() {}, warn() {} }, { fetchImpl: mockFetch });
    assert.equal(fcm.isEnabled(), true);

    assert.equal(fcm.registerToken('admin', 'short').ok, false);
    assert.equal(fcm.registerToken('admin', 'valid-token-0123456789abcdef').ok, true);
    assert.equal(fcm.registerToken('admin', 'stale-token-0123456789abcdef').ok, true);

    // Master alerts OFF -> real alert must NOT send
    const realAlert = { id: 'u_1', event: 'POWER_OUTAGE', label: 'Outage', detail: 'Lost power', simulated: false, ts: Date.now() };
    const skipped = await fcm.sendUpsAlert(realAlert);
    assert.equal(skipped.sent, 0);
    assert.equal(oauthCalls, 0);

    // Turn alerts ON -> sends high-priority encrypted data payload & prunes stale token
    prefs.update('admin', { upsAlertsEnabled: true, alertPowerOutageEnabled: true });
    const sent = await fcm.sendUpsAlert(realAlert);
    assert.equal(sent.sent, 1);
    assert.equal(oauthCalls, 1);
    assert.deepEqual(fcm.getTokens('admin'), ['valid-token-0123456789abcdef']);

    const fcmCall = calls.find((c) => c.url.includes('fcm.googleapis.com'));
    const body = JSON.parse(fcmCall.init.body);
    assert.equal(body.message.android.priority, 'HIGH');
    assert.equal(body.message.notification, undefined);
    const dec = decryptEnvelope({
      envelope: JSON.parse(body.message.data.env),
      key: config.crypto.appKey,
      expectedKeyId: config.crypto.appKeyId,
      aad: FCM_ALERT_AAD,
    });
    assert.equal(dec.type, 'ups_alert');
    assert.equal(dec.alert.event, 'POWER_OUTAGE');

    // Second alert reuses cached OAuth2 token
    const simAlert = { id: 'u_2', event: 'BATTERY_LOW', label: 'Low Batt', detail: 'Test', simulated: true, username: 'admin', ts: Date.now() };
    const sent2 = await fcm.sendUpsAlert(simAlert);
    assert.equal(sent2.sent, 1);
    assert.equal(oauthCalls, 1);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('Login brute-force rate limit and replay nonce rejection', async () => {
  const config = makeTestConfig({ LOGIN_MAX_ATTEMPTS: '2' });
  const fakeMqttBridge = { brokerConnected: false, start() {}, async stop() {} };
  const { server, deviceService, wsServer } = createBackendApp(config, {
    mqttBridge: fakeMqttBridge,
    logger: { log() {}, warn() {}, error() {} },
    publishCommand: async () => {},
  });

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}`;

  try {
    const fixedNonce = nonce();
    const firstEnv = encryptEnvelope({
      payload: { username: 'admin', password: 'bad', ts: Date.now(), nonce: fixedNonce },
      key: config.crypto.appKey,
      keyId: config.crypto.appKeyId,
      aad: buildApiAad('c2s', 'POST', '/api/auth/login'),
    });

    const r1 = await fetch(`${baseUrl}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(firstEnv),
    });
    assert.equal(r1.status, 401);

    // Replaying exact same envelope must be rejected as replay
    const replay = await fetch(`${baseUrl}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(firstEnv),
    });
    assert.equal(replay.status, 401);
    const replayDec = decryptEnvelope({
      envelope: await replay.json(),
      key: config.crypto.appKey,
      expectedKeyId: config.crypto.appKeyId,
      aad: buildApiAad('s2c', 'POST', '/api/auth/login'),
    });
    assert.equal(replayDec.error, 'REPLAY_DETECTED');

    // Second bad login hits max attempts = 2
    const env2 = encryptEnvelope({
      payload: { username: 'admin', password: 'bad', ts: Date.now(), nonce: nonce() },
      key: config.crypto.appKey,
      keyId: config.crypto.appKeyId,
      aad: buildApiAad('c2s', 'POST', '/api/auth/login'),
    });
    await fetch(`${baseUrl}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(env2),
    });

    // Third attempt must be rate-limited (429) even with correct password
    const env3 = encryptEnvelope({
      payload: { username: 'admin', password: 'TestPassword!99', ts: Date.now(), nonce: nonce() },
      key: config.crypto.appKey,
      keyId: config.crypto.appKeyId,
      aad: buildApiAad('c2s', 'POST', '/api/auth/login'),
    });
    const r3 = await fetch(`${baseUrl}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(env3),
    });
    assert.equal(r3.status, 429);
  } finally {
    deviceService.shutdown();
    await wsServer.stop();
    await new Promise((resolve) => server.close(() => resolve()));
  }
});


test('FcmService encrypts high-priority data alerts, caches OAuth2 token, filters prefs, and prunes stale tokens', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fcm-test-'));
  const saPath = path.join(tmpDir, 'sa.json');
  const tokensPath = path.join(tmpDir, 'push-tokens.json');
  const { privateKey } = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
  fs.writeFileSync(
    saPath,
    JSON.stringify({
      project_id: 'demo-power-ctrl',
      client_email: 'fcm-bot@demo-power-ctrl.iam.gserviceaccount.com',
      private_key: privateKey.export({ type: 'pkcs8', format: 'pem' }),
      token_uri: 'https://oauth2.googleapis.com/token',
    })
  );

  const calls = [];
  let oauthCalls = 0;
  const mockFetch = async (url, init) => {
    calls.push({ url, init });
    if (url.includes('oauth2.googleapis.com')) {
      oauthCalls += 1;
      return new Response(JSON.stringify({ access_token: 'tok-abc', expires_in: 3600 }), { status: 200 });
    }
    const parsed = JSON.parse(init.body);
    if (parsed.message.token === 'stale-token-0123456789abcdef') {
      return new Response(JSON.stringify({ error: { status: 'NOT_FOUND', message: 'UNREGISTERED' } }), { status: 404 });
    }
    return new Response(JSON.stringify({ name: 'projects/demo-power-ctrl/messages/1' }), { status: 200 });
  };

  try {
    const config = makeTestConfig({
      FCM_SERVICE_ACCOUNT_PATH: saPath,
      PUSH_TOKENS_STORE_PATH: tokensPath,
    });
    const prefs = new PreferencesService(config);
    const fcm = new FcmService(config, prefs, { log() {}, warn() {} }, { fetchImpl: mockFetch });
    assert.equal(fcm.isEnabled(), true);

    assert.equal(fcm.registerToken('admin', 'short').ok, false);
    assert.equal(fcm.registerToken('admin', 'valid-token-0123456789abcdef').ok, true);
    assert.equal(fcm.registerToken('admin', 'stale-token-0123456789abcdef').ok, true);

    // Master alerts OFF -> real alert must NOT send
    const realAlert = { id: 'u_1', event: 'POWER_OUTAGE', label: 'Outage', detail: 'Lost power', simulated: false, ts: Date.now() };
    const skipped = await fcm.sendUpsAlert(realAlert);
    assert.equal(skipped.sent, 0);
    assert.equal(oauthCalls, 0);

    // Turn alerts ON -> sends high-priority encrypted data payload & prunes stale token
    prefs.update('admin', { upsAlertsEnabled: true, alertPowerOutageEnabled: true });
    const sent = await fcm.sendUpsAlert(realAlert);
    assert.equal(sent.sent, 1);
    assert.equal(oauthCalls, 1);
    assert.deepEqual(fcm.getTokens('admin'), ['valid-token-0123456789abcdef']);

    const fcmCall = calls.find((c) => c.url.includes('fcm.googleapis.com'));
    const body = JSON.parse(fcmCall.init.body);
    assert.equal(body.message.android.priority, 'HIGH');
    assert.equal(body.message.notification, undefined);
    const dec = decryptEnvelope({
      envelope: JSON.parse(body.message.data.env),
      key: config.crypto.appKey,
      expectedKeyId: config.crypto.appKeyId,
      aad: FCM_ALERT_AAD,
    });
    assert.equal(dec.type, 'ups_alert');
    assert.equal(dec.alert.event, 'POWER_OUTAGE');

    // Second alert reuses cached OAuth2 token
    const simAlert = { id: 'u_2', event: 'BATTERY_LOW', label: 'Low Batt', detail: 'Test', simulated: true, username: 'admin', ts: Date.now() };
    const sent2 = await fcm.sendUpsAlert(simAlert);
    assert.equal(sent2.sent, 1);
    assert.equal(oauthCalls, 1);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('JWT login, 30-day rolling refresh, restart persistence, and inactivity expiry', async () => {
  const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-power-jwt-'));
  const storePath = path.join(tempDir, 'sessions.json');
  const config = makeTestConfig({
    SESSION_STORE_PATH: storePath,
    JWT_ACCESS_TTL_MS: '3600000',
    SESSION_TTL_MS: String(30 * 86400000),
  });

  try {
    const auth1 = new AuthService(config);
    const login = auth1.login({ username: 'admin', password: 'TestPassword!99', ip: '127.0.0.1' });
    assert.equal(login.ok, true);

    const { token, refreshToken, sessionId, refreshExpiresAt } = login.session;
    assert.equal(token.split('.').length, 3);
    assert.equal(refreshToken.split('.').length, 3);

    const accessCheck = verifyJwt({ token, secret: config.auth.jwtSecret, expectedType: 'access' });
    assert.equal(accessCheck.ok, true);
    assert.equal(accessCheck.claims.sid, sessionId);

    const refreshCheck = verifyJwt({ token: refreshToken, secret: config.auth.jwtSecret, expectedType: 'refresh' });
    assert.equal(refreshCheck.ok, true);
    const daysValid = (refreshExpiresAt - Date.now()) / 86400000;
    assert.ok(daysValid > 29.9 && daysValid <= 30.1);

    // Simulate backend restart -> brand new AuthService reads sessions.json from disk.
    const authAfterRestart = new AuthService(config);
    assert.ok(authAfterRestart.getSessionByToken(token));

    // Rolling refresh rotates both JWTs and keeps same sessionId + sessionKeyHex.
    const refreshed = authAfterRestart.refreshSession(refreshToken);
    assert.equal(refreshed.ok, true);
    assert.equal(refreshed.session.sessionId, sessionId);
    assert.equal(refreshed.session.sessionKeyHex, login.session.sessionKeyHex);
    assert.notEqual(refreshed.session.refreshToken, refreshToken);

    // Simulate >30 days of inactivity -> refresh must fail with SESSION_EXPIRED.
    const stored = authAfterRestart.sessionsById.get(sessionId);
    stored.lastActiveAt = Date.now() - 31 * 86400000;
    const stale = authAfterRestart.refreshSession(refreshed.session.refreshToken);
    assert.equal(stale.ok, false);
    assert.equal(stale.code, 'SESSION_EXPIRED');

    // Re-login then logout -> refresh must fail after revocation.
    const login2 = authAfterRestart.login({ username: 'admin', password: 'TestPassword!99', ip: '127.0.0.1' });
    authAfterRestart.revokeBySessionId(login2.session.sessionId);
    const afterLogout = authAfterRestart.refreshSession(login2.session.refreshToken);
    assert.equal(afterLogout.ok, false);
  } finally {
    fs.rmSync(tempDir, { recursive: true, force: true });
  }
});

test('User preferences persist as JSON across restarts and validate bounds', () => {
  const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-power-prefs-'));
  const prefsPath = path.join(tempDir, 'preferences.json');
  const config = makeTestConfig({ PREFERENCES_STORE_PATH: prefsPath });

  try {
    const prefs1 = new PreferencesService(config);
    assert.deepEqual(prefs1.get('admin'), {
      pulseDurationMs: 600,
      restartDurationMs: 600,
      forceShutdownDurationMs: 6000,
      safetyConfirmEnabled: false,
      upsAlertsEnabled: false,
      alertPowerOutageEnabled: true,
      alertBatteryLowEnabled: true,
      alertPcOffEnabled: true,
      autoShutdownOnLowBattery: true,
      updatedAt: 0,
    });

    const saved = prefs1.update('admin', {
      pulseDurationMs: 999,
      restartDurationMs: 100,
      forceShutdownDurationMs: 99999,
      safetyConfirmEnabled: true,
      upsAlertsEnabled: true,
    });
    assert.equal(saved.pulseDurationMs, 700); // clamped to max 700 ms
    assert.equal(saved.restartDurationMs, 500); // clamped to min 500 ms
    assert.equal(saved.forceShutdownDurationMs, 8000); // clamped to max 8000 ms
    assert.equal(saved.safetyConfirmEnabled, true);
    assert.equal(saved.upsAlertsEnabled, true);
    assert.ok(fs.existsSync(prefsPath));

    // Simulate server restart -> new instance reloads preferences.json.
    const prefs2 = new PreferencesService(config);
    assert.equal(prefs2.get('admin').pulseDurationMs, 700);
    assert.equal(prefs2.get('admin').restartDurationMs, 500);
    assert.equal(prefs2.get('admin').forceShutdownDurationMs, 8000);
    assert.equal(prefs2.get('admin').safetyConfirmEnabled, true);
    assert.equal(prefs2.get('admin').upsAlertsEnabled, true);
  } finally {
    fs.rmSync(tempDir, { recursive: true, force: true });
  }
});

test('Heartbeat watchdog marks abruptly offline device and clears stale telemetry', async () => {
  const config = makeTestConfig({
    DEVICE_HEARTBEAT_TIMEOUT_MS: '600',
    DEVICE_HEARTBEAT_CHECK_MS: '100',
  });
  const fakeMqttBridge = { brokerConnected: true, start() {}, async stop() {} };
  const published = [];
  const { server, deviceService, wsServer } = createBackendApp(config, {
    mqttBridge: fakeMqttBridge,
    logger: { log() {}, warn() {}, error() {} },
    publishCommand: async (cmd) => {
      published.push(cmd);
    },
  });

  const emittedStates = [];
  deviceService.on('state_change', (snapshot) => emittedStates.push(snapshot));

  try {
    deviceService.handleDeviceTelemetry({
      bootId: 'boot_watchdog_01',
      pcState: 'ON',
      ldrRaw: 812,
      relayActive: false,
      ntpSynced: true,
      rssi: -46,
      uptimeSec: 320,
      freeHeap: 23500,
    });
    assert.equal(deviceService.getSnapshot().online, true);
    assert.equal(deviceService.getSnapshot().rssi, -46);
    assert.equal(deviceService.getSnapshot().uptimeSec, 320);

    // Wait for watchdog to detect missing heartbeat (simulates abrupt unplug).
    await new Promise((resolve) => setTimeout(resolve, 900));

    const offline = deviceService.getSnapshot();
    assert.equal(offline.online, false);
    assert.equal(offline.offlineReason, 'heartbeat_timeout');
    assert.equal(offline.pcState, 'UNKNOWN');
    assert.equal(offline.ldrRaw, null);
    assert.equal(offline.rssi, null);
    assert.equal(offline.uptimeSec, null);
    assert.equal(offline.freeHeap, null);
    assert.equal(offline.ntpSynced, false);
    assert.ok(offline.lastSeenAt > 0);
    assert.ok(emittedStates.some((s) => s.online === false && s.offlineReason === 'heartbeat_timeout'));

    // Triggering right after drop returns 503 immediately instead of hanging for ACK timeout.
    const res = await deviceService.triggerPowerPulse({
      username: 'admin',
      idempotencyKey: 'click-stale-watchdog-01',
      durationMs: 600,
      publishCommand: async (cmd) => published.push(cmd),
    });
    assert.equal(res.ok, false);
    assert.equal(res.status, 503);
    assert.equal(res.code, 'DEVICE_OFFLINE');
    assert.equal(published.length, 0);
  } finally {
    deviceService.shutdown();
    await wsServer.stop();
    await new Promise((resolve) => server.close(() => resolve()));
  }
});


test('FcmService encrypts high-priority data alerts, caches OAuth2 token, filters prefs, and prunes stale tokens', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fcm-test-'));
  const saPath = path.join(tmpDir, 'sa.json');
  const tokensPath = path.join(tmpDir, 'push-tokens.json');
  const { privateKey } = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
  fs.writeFileSync(
    saPath,
    JSON.stringify({
      project_id: 'demo-power-ctrl',
      client_email: 'fcm-bot@demo-power-ctrl.iam.gserviceaccount.com',
      private_key: privateKey.export({ type: 'pkcs8', format: 'pem' }),
      token_uri: 'https://oauth2.googleapis.com/token',
    })
  );

  const calls = [];
  let oauthCalls = 0;
  const mockFetch = async (url, init) => {
    calls.push({ url, init });
    if (url.includes('oauth2.googleapis.com')) {
      oauthCalls += 1;
      return new Response(JSON.stringify({ access_token: 'tok-abc', expires_in: 3600 }), { status: 200 });
    }
    const parsed = JSON.parse(init.body);
    if (parsed.message.token === 'stale-token-0123456789abcdef') {
      return new Response(JSON.stringify({ error: { status: 'NOT_FOUND', message: 'UNREGISTERED' } }), { status: 404 });
    }
    return new Response(JSON.stringify({ name: 'projects/demo-power-ctrl/messages/1' }), { status: 200 });
  };

  try {
    const config = makeTestConfig({
      FCM_SERVICE_ACCOUNT_PATH: saPath,
      PUSH_TOKENS_STORE_PATH: tokensPath,
    });
    const prefs = new PreferencesService(config);
    const fcm = new FcmService(config, prefs, { log() {}, warn() {} }, { fetchImpl: mockFetch });
    assert.equal(fcm.isEnabled(), true);

    assert.equal(fcm.registerToken('admin', 'short').ok, false);
    assert.equal(fcm.registerToken('admin', 'valid-token-0123456789abcdef').ok, true);
    assert.equal(fcm.registerToken('admin', 'stale-token-0123456789abcdef').ok, true);

    // Master alerts OFF -> real alert must NOT send
    const realAlert = { id: 'u_1', event: 'POWER_OUTAGE', label: 'Outage', detail: 'Lost power', simulated: false, ts: Date.now() };
    const skipped = await fcm.sendUpsAlert(realAlert);
    assert.equal(skipped.sent, 0);
    assert.equal(oauthCalls, 0);

    // Turn alerts ON -> sends high-priority encrypted data payload & prunes stale token
    prefs.update('admin', { upsAlertsEnabled: true, alertPowerOutageEnabled: true });
    const sent = await fcm.sendUpsAlert(realAlert);
    assert.equal(sent.sent, 1);
    assert.equal(oauthCalls, 1);
    assert.deepEqual(fcm.getTokens('admin'), ['valid-token-0123456789abcdef']);

    const fcmCall = calls.find((c) => c.url.includes('fcm.googleapis.com'));
    const body = JSON.parse(fcmCall.init.body);
    assert.equal(body.message.android.priority, 'HIGH');
    assert.equal(body.message.notification, undefined);
    const dec = decryptEnvelope({
      envelope: JSON.parse(body.message.data.env),
      key: config.crypto.appKey,
      expectedKeyId: config.crypto.appKeyId,
      aad: FCM_ALERT_AAD,
    });
    assert.equal(dec.type, 'ups_alert');
    assert.equal(dec.alert.event, 'POWER_OUTAGE');

    // Second alert reuses cached OAuth2 token
    const simAlert = { id: 'u_2', event: 'BATTERY_LOW', label: 'Low Batt', detail: 'Test', simulated: true, username: 'admin', ts: Date.now() };
    const sent2 = await fcm.sendUpsAlert(simAlert);
    assert.equal(sent2.sent, 1);
    assert.equal(oauthCalls, 1);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('Force shutdown endpoint enforces 4-8s clamping, idempotency, and mutex', async () => {
  const config = makeTestConfig({ COMMAND_COOLDOWN_MS: '1000', COMMAND_ACK_TIMEOUT_MS: '2000' });
  const published = [];
  const fakeMqttBridge = { brokerConnected: true, start() {}, async stop() {} };
  const { server, deviceService, wsServer } = createBackendApp(config, {
    mqttBridge: fakeMqttBridge,
    logger: { log() {}, warn() {}, error() {} },
    publishCommand: async (cmd) => {
      published.push(cmd);
    },
  });

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}`;

  async function apiPost(route, body, key, keyId, token) {
    const env = encryptEnvelope({
      payload: { ...body, ts: Date.now(), nonce: nonce() },
      key,
      keyId,
      aad: buildApiAad('c2s', 'POST', route),
    });
    const res = await fetch(`${baseUrl}${route}`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
      },
      body: JSON.stringify(env),
    });
    const dec = decryptEnvelope({
      envelope: await res.json(),
      key,
      expectedKeyId: keyId,
      aad: buildApiAad('s2c', 'POST', route),
    });
    return { status: res.status, data: dec };
  }

  try {
    const login = await apiPost(
      '/api/auth/login',
      { username: 'admin', password: 'TestPassword!99' },
      config.crypto.appKey,
      config.crypto.appKeyId
    );
    const { token, sessionId, sessionKeyHex } = login.data;
    const sessionKey = Buffer.from(sessionKeyHex, 'hex');

    // Offline force shutdown must fail with 503
    const offline = await apiPost(
      '/api/device/force-shutdown',
      { idempotencyKey: 'fs-offline-0001', durationMs: 6000 },
      sessionKey,
      sessionId,
      token
    );
    assert.equal(offline.status, 503);

    deviceService.handleDeviceStatus({ event: 'online', bootId: 'boot_fs_01', ntpSynced: true });

    // Clamps out-of-range duration (99999 -> 8000) and publishes FORCE_SHUTDOWN action
    const fs1 = await apiPost(
      '/api/device/force-shutdown',
      { idempotencyKey: 'fs-once-0001', durationMs: 99999 },
      sessionKey,
      sessionId,
      token
    );
    assert.equal(fs1.status, 202);
    assert.equal(published.length, 1);
    assert.equal(published[0].action, 'FORCE_SHUTDOWN');
    assert.equal(published[0].durationMs, 8000);

    // Duplicate retry does not publish again
    const fsDup = await apiPost(
      '/api/device/force-shutdown',
      { idempotencyKey: 'fs-once-0001', durationMs: 6000 },
      sessionKey,
      sessionId,
      token
    );
    assert.equal(fsDup.status, 200);
    assert.equal(fsDup.data.deduplicated, true);
    assert.equal(published.length, 1);

    // Normal power pulse while force shutdown active returns 409
    const concurrentPulse = await apiPost(
      '/api/device/power',
      { idempotencyKey: 'pulse-during-fs-01', durationMs: 600 },
      sessionKey,
      sessionId,
      token
    );
    assert.equal(concurrentPulse.status, 409);

    // ACK completes cleanly
    deviceService.handleDeviceAck({ cmdId: published[0].cmdId, status: 'started' });
    deviceService.handleDeviceAck({ cmdId: published[0].cmdId, status: 'completed' });
    assert.equal(deviceService.getSnapshot().commandInProgress, false);
    assert.equal(deviceService.getSnapshot().lastCommand.action, 'FORCE_SHUTDOWN');
    assert.equal(deviceService.getSnapshot().lastCommand.status, 'completed');
  } finally {
    deviceService.shutdown();
    await wsServer.stop();
    await new Promise((resolve) => server.close(() => resolve()));
  }
});

test('FcmService encrypts high-priority data alerts, caches OAuth2 token, filters prefs, and prunes stale tokens', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fcm-test-'));
  const saPath = path.join(tmpDir, 'sa.json');
  const tokensPath = path.join(tmpDir, 'push-tokens.json');
  const { privateKey } = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
  fs.writeFileSync(
    saPath,
    JSON.stringify({
      project_id: 'demo-power-ctrl',
      client_email: 'fcm-bot@demo-power-ctrl.iam.gserviceaccount.com',
      private_key: privateKey.export({ type: 'pkcs8', format: 'pem' }),
      token_uri: 'https://oauth2.googleapis.com/token',
    })
  );

  const calls = [];
  let oauthCalls = 0;
  const mockFetch = async (url, init) => {
    calls.push({ url, init });
    if (url.includes('oauth2.googleapis.com')) {
      oauthCalls += 1;
      return new Response(JSON.stringify({ access_token: 'tok-abc', expires_in: 3600 }), { status: 200 });
    }
    const parsed = JSON.parse(init.body);
    if (parsed.message.token === 'stale-token-0123456789abcdef') {
      return new Response(JSON.stringify({ error: { status: 'NOT_FOUND', message: 'UNREGISTERED' } }), { status: 404 });
    }
    return new Response(JSON.stringify({ name: 'projects/demo-power-ctrl/messages/1' }), { status: 200 });
  };

  try {
    const config = makeTestConfig({
      FCM_SERVICE_ACCOUNT_PATH: saPath,
      PUSH_TOKENS_STORE_PATH: tokensPath,
    });
    const prefs = new PreferencesService(config);
    const fcm = new FcmService(config, prefs, { log() {}, warn() {} }, { fetchImpl: mockFetch });
    assert.equal(fcm.isEnabled(), true);

    assert.equal(fcm.registerToken('admin', 'short').ok, false);
    assert.equal(fcm.registerToken('admin', 'valid-token-0123456789abcdef').ok, true);
    assert.equal(fcm.registerToken('admin', 'stale-token-0123456789abcdef').ok, true);

    // Master alerts OFF -> real alert must NOT send
    const realAlert = { id: 'u_1', event: 'POWER_OUTAGE', label: 'Outage', detail: 'Lost power', simulated: false, ts: Date.now() };
    const skipped = await fcm.sendUpsAlert(realAlert);
    assert.equal(skipped.sent, 0);
    assert.equal(oauthCalls, 0);

    // Turn alerts ON -> sends high-priority encrypted data payload & prunes stale token
    prefs.update('admin', { upsAlertsEnabled: true, alertPowerOutageEnabled: true });
    const sent = await fcm.sendUpsAlert(realAlert);
    assert.equal(sent.sent, 1);
    assert.equal(oauthCalls, 1);
    assert.deepEqual(fcm.getTokens('admin'), ['valid-token-0123456789abcdef']);

    const fcmCall = calls.find((c) => c.url.includes('fcm.googleapis.com'));
    const body = JSON.parse(fcmCall.init.body);
    assert.equal(body.message.android.priority, 'HIGH');
    assert.equal(body.message.notification, undefined);
    const dec = decryptEnvelope({
      envelope: JSON.parse(body.message.data.env),
      key: config.crypto.appKey,
      expectedKeyId: config.crypto.appKeyId,
      aad: FCM_ALERT_AAD,
    });
    assert.equal(dec.type, 'ups_alert');
    assert.equal(dec.alert.event, 'POWER_OUTAGE');

    // Second alert reuses cached OAuth2 token
    const simAlert = { id: 'u_2', event: 'BATTERY_LOW', label: 'Low Batt', detail: 'Test', simulated: true, username: 'admin', ts: Date.now() };
    const sent2 = await fcm.sendUpsAlert(simAlert);
    assert.equal(sent2.sent, 1);
    assert.equal(oauthCalls, 1);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
