import http from 'node:http';
import { pathToFileURL } from 'node:url';
import express from 'express';
import helmet from 'helmet';
import { loadConfig } from './config.js';
import { AuthService } from './auth/authService.js';
import { DeviceService } from './device/deviceService.js';
import { MqttBridge } from './mqtt/mqttBridge.js';
import { PreferencesService } from './preferences/preferencesService.js';
import { FcmService } from './push/fcmService.js';
import { RealtimeWsServer } from './ws/wsServer.js';
import {
  ENCRYPTION_HEADER,
  buildApiAad,
  decryptEnvelope,
  encryptEnvelope,
} from './crypto/envelope.js';

function extractBearerToken(req) {
  const header = req.headers.authorization || '';
  if (!header.startsWith('Bearer ')) return null;
  return header.slice(7).trim();
}

function getEnvelopeFromRequest(req) {
  if (req.method === 'GET' || req.method === 'DELETE') {
    const rawHeader = req.headers['x-enc-envelope'];
    if (typeof rawHeader !== 'string' || !rawHeader) {
      throw new Error('Missing X-Enc-Envelope header.');
    }
    return JSON.parse(rawHeader);
  }
  return req.body;
}

export function createBackendApp(config, deps = {}) {
  const authService = deps.authService || new AuthService(config);
  const deviceService = deps.deviceService || new DeviceService(config);
  const logger = deps.logger || console;
  const preferencesService = deps.preferencesService || new PreferencesService(config);
  const fcmService = deps.fcmService || new FcmService(config, preferencesService, logger);
  const publishCommand = deps.publishCommand || ((cmd) => mqttBridge.publishCommand(cmd));

  const app = express();
  app.disable('x-powered-by');
  if (config.trustProxy) {
    app.set('trust proxy', 1);
  }

  app.use(helmet());
  app.use(express.json({ limit: '16kb' }));

  const mqttBridge = deps.mqttBridge || new MqttBridge(config, deviceService, logger);
  const server = http.createServer(app);
  const wsServer = new RealtimeWsServer({
    server,
    config,
    authService,
    deviceService,
    preferencesService,
    logger,
  });

  const onUpsAlertForFcm = (alert) => {
    void fcmService.sendUpsAlert(alert);
  };
  deviceService.on('ups_alert', onUpsAlertForFcm);

  function sendEncrypted(res, req, status, payload, key, keyId) {
    const path = req.originalUrl.split('?')[0];
    const envelope = encryptEnvelope({
      payload,
      key,
      keyId,
      aad: buildApiAad('s2c', req.method, path),
    });
    res.setHeader('X-Encryption', ENCRYPTION_HEADER);
    return res.status(status).json(envelope);
  }

  function requireAppEncrypted(req, res, next) {
    const path = req.originalUrl.split('?')[0];
    let envelope;
    try {
      envelope = getEnvelopeFromRequest(req);
    } catch {
      return res.status(400).json({ error: 'ENVELOPE_REQUIRED', message: 'Encrypted AES-256-GCM envelope is required.' });
    }

    let payload;
    try {
      payload = decryptEnvelope({
        envelope,
        key: config.crypto.appKey,
        expectedKeyId: config.crypto.appKeyId,
        aad: buildApiAad('c2s', req.method, path),
      });
    } catch {
      return sendEncrypted(
        res,
        req,
        400,
        { error: 'DECRYPT_FAILED', message: 'Failed to decrypt or authenticate request envelope.' },
        config.crypto.appKey,
        config.crypto.appKeyId
      );
    }

    const replay = authService.checkFreshnessAndNonce(payload, `app:${path}`);
    if (!replay.ok) {
      return sendEncrypted(
        res,
        req,
        401,
        { error: replay.code, message: replay.message },
        config.crypto.appKey,
        config.crypto.appKeyId
      );
    }

    req.decryptedBody = payload;
    return next();
  }

  function requireSessionEncrypted(req, res, next) {
    const token = extractBearerToken(req);
    const verified = authService.verifyAccessToken(token);
    if (!verified.ok) {
      return res.status(401).json({
        error: verified.code === 'TOKEN_EXPIRED' ? 'TOKEN_EXPIRED' : 'UNAUTHORIZED',
        message: verified.message || 'Valid session token required.',
      });
    }
    const session = verified.session;

    const path = req.originalUrl.split('?')[0];
    let envelope;
    try {
      envelope = getEnvelopeFromRequest(req);
    } catch {
      return sendEncrypted(
        res,
        req,
        400,
        { error: 'ENVELOPE_REQUIRED', message: 'Encrypted AES-256-GCM envelope is required.' },
        session.sessionKey,
        session.sessionId
      );
    }

    let payload;
    try {
      payload = decryptEnvelope({
        envelope,
        key: session.sessionKey,
        expectedKeyId: session.sessionId,
        aad: buildApiAad('c2s', req.method, path),
      });
    } catch {
      return sendEncrypted(
        res,
        req,
        400,
        { error: 'DECRYPT_FAILED', message: 'Failed to decrypt or authenticate session envelope.' },
        session.sessionKey,
        session.sessionId
      );
    }

    const replay = authService.checkFreshnessAndNonce(payload, `sess:${session.sessionId}`);
    if (!replay.ok) {
      return sendEncrypted(
        res,
        req,
        401,
        { error: replay.code, message: replay.message },
        session.sessionKey,
        session.sessionId
      );
    }

    req.session = session;
    req.decryptedBody = payload;
    return next();
  }

  // Minimal plaintext liveness probe (contains zero sensitive data).
  app.get('/api/health', (_req, res) => {
    res.json({
      status: 'ok',
      encryption: ENCRYPTION_HEADER,
      mqttConnected: mqttBridge.brokerConnected ?? false,
      time: Date.now(),
    });
  });

  app.post('/api/auth/login', requireAppEncrypted, (req, res) => {
    const result = authService.login({
      username: req.decryptedBody.username,
      password: req.decryptedBody.password,
      ip: req.ip,
    });

    if (!result.ok) {
      return sendEncrypted(
        res,
        req,
        result.status,
        {
          error: result.code,
          message: result.message,
          retryAfterSec: result.retryAfterSec,
        },
        config.crypto.appKey,
        config.crypto.appKeyId
      );
    }

    return sendEncrypted(
      res,
      req,
      200,
      {
        ...result.session,
        deviceId: config.deviceId,
        serverTime: Date.now(),
      },
      config.crypto.appKey,
      config.crypto.appKeyId
    );
  });

  app.post('/api/auth/refresh', requireAppEncrypted, (req, res) => {
    const result = authService.refreshSession(req.decryptedBody.refreshToken);
    if (!result.ok) {
      return sendEncrypted(
        res,
        req,
        result.status,
        { error: result.code, message: result.message },
        config.crypto.appKey,
        config.crypto.appKeyId
      );
    }

    return sendEncrypted(
      res,
      req,
      200,
      {
        ...result.session,
        deviceId: config.deviceId,
        serverTime: Date.now(),
      },
      config.crypto.appKey,
      config.crypto.appKeyId
    );
  });

  app.get('/api/auth/me', requireSessionEncrypted, (req, res) => {
    return sendEncrypted(
      res,
      req,
      200,
      {
        username: req.session.username,
        sessionId: req.session.sessionId,
        expiresAt: req.session.expiresAt,
        deviceId: config.deviceId,
      },
      req.session.sessionKey,
      req.session.sessionId
    );
  });

  app.post('/api/auth/logout', requireSessionEncrypted, (req, res) => {
    const { sessionId, sessionKey } = req.session;
    authService.revokeBySessionId(sessionId);
    wsServer.disconnectSession(sessionId);
    return sendEncrypted(
      res,
      req,
      200,
      { loggedOut: true },
      sessionKey,
      sessionId
    );
  });

  app.get('/api/device/state', requireSessionEncrypted, (req, res) => {
    return sendEncrypted(
      res,
      req,
      200,
      {
        state: deviceService.getSnapshot(),
        commands: deviceService.getCommandHistory(),
        preferences: preferencesService.get(req.session.username),
      },
      req.session.sessionKey,
      req.session.sessionId
    );
  });

  app.get('/api/preferences', requireSessionEncrypted, (req, res) => {
    return sendEncrypted(
      res,
      req,
      200,
      { preferences: preferencesService.get(req.session.username) },
      req.session.sessionKey,
      req.session.sessionId
    );
  });

  app.put('/api/preferences', requireSessionEncrypted, (req, res) => {
    const turningMasterOn =
      req.decryptedBody.upsAlertsEnabled === true &&
      !preferencesService.get(req.session.username).upsAlertsEnabled;
    const patch = {
      pulseDurationMs: req.decryptedBody.pulseDurationMs,
      restartDurationMs: req.decryptedBody.restartDurationMs,
      forceShutdownDurationMs: req.decryptedBody.forceShutdownDurationMs,
      safetyConfirmEnabled: req.decryptedBody.safetyConfirmEnabled,
      upsAlertsEnabled: req.decryptedBody.upsAlertsEnabled,
      alertPowerOutageEnabled: turningMasterOn && req.decryptedBody.alertPowerOutageEnabled === undefined
        ? true
        : req.decryptedBody.alertPowerOutageEnabled,
      alertBatteryLowEnabled: turningMasterOn && req.decryptedBody.alertBatteryLowEnabled === undefined
        ? true
        : req.decryptedBody.alertBatteryLowEnabled,
      alertPcOffEnabled: turningMasterOn && req.decryptedBody.alertPcOffEnabled === undefined
        ? true
        : req.decryptedBody.alertPcOffEnabled,
      autoShutdownOnLowBattery: turningMasterOn && req.decryptedBody.autoShutdownOnLowBattery === undefined
        ? true
        : req.decryptedBody.autoShutdownOnLowBattery,
    };
    const updated = preferencesService.update(req.session.username, patch);

    if (
      (req.decryptedBody.autoShutdownOnLowBattery !== undefined || turningMasterOn) &&
      deviceService.state.online &&
      deviceService.state.bootId
    ) {
      deviceService
        .triggerSetAutoShutdown({
          username: req.session.username,
          enabled: updated.autoShutdownOnLowBattery,
          publishCommand,
        })
        .catch((err) => logger.warn('[UPS] Could not sync autoShutdown to Controller:', err?.message || err));
    }

    return sendEncrypted(
      res,
      req,
      200,
      { preferences: updated },
      req.session.sessionKey,
      req.session.sessionId
    );
  });

  app.post('/api/device/power', requireSessionEncrypted, async (req, res) => {
    const result = await deviceService.triggerPowerPulse({
      username: req.session.username,
      idempotencyKey: req.decryptedBody.idempotencyKey,
      durationMs: req.decryptedBody.durationMs,
      publishCommand,
    });

    if (!result.ok) {
      return sendEncrypted(
        res,
        req,
        result.status,
        {
          error: result.code,
          message: result.message,
          retryAfterMs: result.retryAfterMs,
          state: deviceService.getSnapshot(),
        },
        req.session.sessionKey,
        req.session.sessionId
      );
    }

    return sendEncrypted(
      res,
      req,
      result.deduplicated ? 200 : 202,
      {
        deduplicated: result.deduplicated,
        command: result.command,
        state: deviceService.getSnapshot(),
      },
      req.session.sessionKey,
      req.session.sessionId
    );
  });

  app.post('/api/device/restart', requireSessionEncrypted, async (req, res) => {
    const result = await deviceService.triggerRestart({
      username: req.session.username,
      idempotencyKey: req.decryptedBody.idempotencyKey,
      durationMs: req.decryptedBody.durationMs,
      publishCommand,
    });

    if (!result.ok) {
      return sendEncrypted(
        res,
        req,
        result.status,
        {
          error: result.code,
          message: result.message,
          retryAfterMs: result.retryAfterMs,
          state: deviceService.getSnapshot(),
        },
        req.session.sessionKey,
        req.session.sessionId
      );
    }

    return sendEncrypted(
      res,
      req,
      result.deduplicated ? 200 : 202,
      {
        deduplicated: result.deduplicated,
        command: result.command,
        state: deviceService.getSnapshot(),
      },
      req.session.sessionKey,
      req.session.sessionId
    );
  });

  app.post('/api/device/ups/simulate', requireSessionEncrypted, (req, res) => {
    const result = deviceService.emitUpsAlert(req.decryptedBody.event, {
      simulated: true,
      username: req.session.username,
      pulseMs: req.decryptedBody.pulseMs,
    });
    if (!result.ok) {
      return sendEncrypted(
        res,
        req,
        result.status,
        { error: result.code, message: result.message },
        req.session.sessionKey,
        req.session.sessionId
      );
    }
    return sendEncrypted(
      res,
      req,
      200,
      { alert: result.alert },
      req.session.sessionKey,
      req.session.sessionId
    );
  });

  app.post('/api/device/force-shutdown', requireSessionEncrypted, async (req, res) => {
    const result = await deviceService.triggerForceShutdown({
      username: req.session.username,
      idempotencyKey: req.decryptedBody.idempotencyKey,
      durationMs: req.decryptedBody.durationMs,
      publishCommand,
    });

    if (!result.ok) {
      return sendEncrypted(
        res,
        req,
        result.status,
        {
          error: result.code,
          message: result.message,
          retryAfterMs: result.retryAfterMs,
          state: deviceService.getSnapshot(),
        },
        req.session.sessionKey,
        req.session.sessionId
      );
    }

    return sendEncrypted(
      res,
      req,
      result.deduplicated ? 200 : 202,
      {
        deduplicated: result.deduplicated,
        command: result.command,
        state: deviceService.getSnapshot(),
      },
      req.session.sessionKey,
      req.session.sessionId
    );
  });

  app.post('/api/device/hotspot', requireSessionEncrypted, async (req, res) => {
    const result = await deviceService.triggerHotspotAction({
      username: req.session.username,
      idempotencyKey: req.decryptedBody.idempotencyKey,
      action: req.decryptedBody.action,
      publishCommand,
    });

    if (!result.ok) {
      return sendEncrypted(
        res,
        req,
        result.status,
        {
          error: result.code,
          message: result.message,
          state: deviceService.getSnapshot(),
        },
        req.session.sessionKey,
        req.session.sessionId
      );
    }

    return sendEncrypted(
      res,
      req,
      result.deduplicated ? 200 : 202,
      {
        deduplicated: result.deduplicated,
        command: result.command,
        state: deviceService.getSnapshot(),
      },
      req.session.sessionKey,
      req.session.sessionId
    );
  });

  app.post('/api/device/ldr-thresholds', requireSessionEncrypted, async (req, res) => {
    const result = await deviceService.triggerSetLdrThresholds({
      username: req.session.username,
      idempotencyKey: req.decryptedBody.idempotencyKey,
      onThreshold: req.decryptedBody.onThreshold,
      offThreshold: req.decryptedBody.offThreshold,
      reset: req.decryptedBody.reset,
      publishCommand,
    });

    if (!result.ok) {
      return sendEncrypted(
        res,
        req,
        result.status,
        {
          error: result.code,
          message: result.message,
          state: deviceService.getSnapshot(),
        },
        req.session.sessionKey,
        req.session.sessionId
      );
    }

    return sendEncrypted(
      res,
      req,
      result.deduplicated ? 200 : 202,
      {
        deduplicated: result.deduplicated,
        command: result.command,
        state: deviceService.getSnapshot(),
      },
      req.session.sessionKey,
      req.session.sessionId
    );
  });

  app.post('/api/device/push-token', requireSessionEncrypted, (req, res) => {
    const result = fcmService.registerToken(req.session.username, req.decryptedBody.token);
    if (!result.ok) {
      return sendEncrypted(
        res,
        req,
        result.status,
        { error: result.code, message: result.message },
        req.session.sessionKey,
        req.session.sessionId
      );
    }
    return sendEncrypted(
      res,
      req,
      200,
      { ok: true, count: result.count, fcmEnabled: fcmService.isEnabled() },
      req.session.sessionKey,
      req.session.sessionId
    );
  });

  app.delete('/api/device/push-token', requireSessionEncrypted, (req, res) => {
    fcmService.unregisterToken(req.session.username, req.decryptedBody.token);
    return sendEncrypted(
      res,
      req,
      200,
      { ok: true },
      req.session.sessionKey,
      req.session.sessionId
    );
  });

  app.get('/api/device/commands', requireSessionEncrypted, (req, res) => {
    return sendEncrypted(
      res,
      req,
      200,
      { commands: deviceService.getCommandHistory() },
      req.session.sessionKey,
      req.session.sessionId
    );
  });

  app.use((_req, res) => {
    res.status(404).json({ error: 'NOT_FOUND', message: 'Route not found.' });
  });

  app.use((err, _req, res, _next) => {
    if (err?.type === 'entity.parse.failed') {
      res.status(400).json({ error: 'INVALID_JSON', message: 'Malformed JSON body.' });
      return;
    }
    logger.error('[HTTP] Unhandled error:', err?.message || err);
    res.status(500).json({ error: 'INTERNAL_ERROR', message: 'Internal server error.' });
  });

  return { app, server, authService, deviceService, preferencesService, fcmService, mqttBridge, wsServer };
}

async function main() {
  const config = loadConfig();
  for (const warning of config.warnings) {
    console.warn(`[WARN] ${warning}`);
  }

  const { server, deviceService, mqttBridge, wsServer } = createBackendApp(config);
  mqttBridge.start();

  server.listen(config.port, config.host, () => {
    console.log(`[HTTP/WS] Listening on http://${config.host}:${config.port} (encryption=${ENCRYPTION_HEADER})`);
    console.log(`[DEVICE] Watching ${config.deviceId} on prefix "${config.topicPrefix}"`);
  });

  let shuttingDown = false;
  async function shutdown(signal) {
    if (shuttingDown) return;
    shuttingDown = true;
    console.log(`\n[SYS] Received ${signal}, shutting down...`);
    deviceService.shutdown();
    await wsServer.stop();
    await mqttBridge.stop();
    await new Promise((resolve) => server.close(() => resolve()));
    process.exit(0);
  }

  process.on('SIGINT', () => shutdown('SIGINT'));
  process.on('SIGTERM', () => shutdown('SIGTERM'));
}

const isEntrypoint =
  process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href;
if (isEntrypoint) {
  main().catch((err) => {
    console.error('[FATAL]', err.message);
    process.exit(1);
  });
}
