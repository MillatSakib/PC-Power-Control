import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import dotenv from 'dotenv';

dotenv.config();

const DEFAULT_MQTT_KEY_HEX =
  '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef';
const DEFAULT_APP_KEY_HEX =
  'fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210';

function parseHexKey(name, rawValue, fallbackHex) {
  const value = (rawValue || fallbackHex || '').trim().toLowerCase();
  if (!/^[0-9a-f]{64}$/.test(value)) {
    throw new Error(`${name} must be exactly 64 hex characters (32 bytes / 256-bit key).`);
  }
  return {
    hex: value,
    buffer: Buffer.from(value, 'hex'),
    isDefault: value === fallbackHex,
  };
}

function parseIntInRange(name, rawValue, fallback, min, max) {
  if (rawValue === undefined || rawValue === '') return fallback;
  const parsed = Number.parseInt(rawValue, 10);
  if (!Number.isFinite(parsed) || parsed < min || parsed > max) {
    throw new Error(`${name} must be an integer between ${min} and ${max}.`);
  }
  return parsed;
}

function parseBool(rawValue, fallback) {
  if (rawValue === undefined || rawValue === '') return fallback;
  return rawValue === 'true' || rawValue === '1';
}

export function hashPassword(password, salt = crypto.randomBytes(16).toString('hex')) {
  const hash = crypto.scryptSync(password, salt, 64).toString('hex');
  return { salt, hash };
}

export function loadConfig(env = process.env) {
  const nodeEnv = env.NODE_ENV || 'development';
  const isProduction = nodeEnv === 'production';

  const adminUsername = (env.ADMIN_USERNAME || 'admin').trim();
  const adminPassword = env.ADMIN_PASSWORD || 'ChangeMe!2026';

  const mqttKey = parseHexKey('MQTT_APP_KEY_HEX', env.MQTT_APP_KEY_HEX, DEFAULT_MQTT_KEY_HEX);
  const appKey = parseHexKey('APP_PAYLOAD_KEY_HEX', env.APP_PAYLOAD_KEY_HEX, DEFAULT_APP_KEY_HEX);

  if (mqttKey.hex === appKey.hex) {
    throw new Error('MQTT_APP_KEY_HEX and APP_PAYLOAD_KEY_HEX must be different keys.');
  }

  const relayMinDurationMs = parseIntInRange(
    'RELAY_MIN_DURATION_MS',
    env.RELAY_MIN_DURATION_MS,
    500,
    500,
    700
  );
  const relayMaxDurationMs = parseIntInRange(
    'RELAY_MAX_DURATION_MS',
    env.RELAY_MAX_DURATION_MS,
    700,
    relayMinDurationMs,
    700
  );
  const relayDefaultDurationMs = parseIntInRange(
    'RELAY_DEFAULT_DURATION_MS',
    env.RELAY_DEFAULT_DURATION_MS,
    600,
    relayMinDurationMs,
    relayMaxDurationMs
  );

  const deviceId = (env.MQTT_DEVICE_ID || 'pc-01').trim();
  const topicPrefix = (env.MQTT_TOPIC_PREFIX || 'pc').trim().replace(/\/+$/g, '');

  const caCertPath = (env.MQTT_CA_CERT_PATH || '').trim();
  const mqttCaCert = caCertPath ? fs.readFileSync(caCertPath, 'utf8') : undefined;

  const rawJwtSecret = (env.JWT_SECRET || '').trim();
  const jwtSecret =
    rawJwtSecret.length >= 32
      ? rawJwtSecret
      : crypto.createHmac('sha256', appKey.buffer).update('pc-power-jwt-v1').digest('hex');

  const sessionStorePath =
    env.SESSION_STORE_PATH !== undefined
      ? env.SESSION_STORE_PATH.trim() || null
      : nodeEnv === 'test'
        ? null
        : path.resolve(process.cwd(), 'data', 'sessions.json');

  const preferencesStorePath =
    env.PREFERENCES_STORE_PATH !== undefined
      ? env.PREFERENCES_STORE_PATH.trim() || null
      : nodeEnv === 'test'
        ? null
        : path.resolve(process.cwd(), 'data', 'preferences.json');

  const pushTokensStorePath =
    env.PUSH_TOKENS_STORE_PATH !== undefined
      ? env.PUSH_TOKENS_STORE_PATH.trim() || null
      : nodeEnv === 'test'
        ? null
        : path.resolve(process.cwd(), 'data', 'push-tokens.json');

  const fcmServiceAccountPath = (env.FCM_SERVICE_ACCOUNT_PATH || '').trim() || null;

  const warnings = [];
  if (adminPassword === 'ChangeMe!2026') {
    warnings.push('Using default hardcoded ADMIN_PASSWORD. Override ADMIN_PASSWORD in .env for production.');
  }
  if (mqttKey.isDefault) {
    warnings.push('Using sample MQTT_APP_KEY_HEX. Run "npm run gen-keys" before deploying.');
  }
  if (appKey.isDefault) {
    warnings.push('Using sample APP_PAYLOAD_KEY_HEX. Run "npm run gen-keys" before deploying.');
  }
  if (!rawJwtSecret) {
    warnings.push('JWT_SECRET not set; deriving stable dev secret from APP_PAYLOAD_KEY_HEX.');
  }
  if (isProduction && (mqttKey.isDefault || appKey.isDefault || rawJwtSecret.length < 32)) {
    throw new Error('Refusing to start in production with sample encryption keys or missing JWT_SECRET (min 32 chars).');
  }

  return {
    nodeEnv,
    isProduction,
    host: env.HOST || '0.0.0.0',
    port: parseIntInRange('PORT', env.PORT, 3000, 1, 65535),
    trustProxy: parseBool(env.TRUST_PROXY, false),
    adminUsername,
    adminPasswordHash: hashPassword(adminPassword),
    deviceId,
    topicPrefix,
    preferencesStorePath,
    pushTokensStorePath,
    fcm: {
      serviceAccountPath: fcmServiceAccountPath,
    },
    topics: {
      status: `${topicPrefix}/${deviceId}/status`,
      telemetry: `${topicPrefix}/${deviceId}/telemetry`,
      ack: `${topicPrefix}/${deviceId}/ack`,
      cmd: `${topicPrefix}/${deviceId}/cmd`,
    },
    relay: {
      minDurationMs: relayMinDurationMs,
      maxDurationMs: relayMaxDurationMs,
      defaultDurationMs: relayDefaultDurationMs,
      forceShutdownMinMs: 4000,
      forceShutdownMaxMs: 8000,
      forceShutdownDefaultMs: parseIntInRange(
        'FORCE_SHUTDOWN_DEFAULT_MS',
        env.FORCE_SHUTDOWN_DEFAULT_MS,
        6000,
        4000,
        8000
      ),
      cooldownMs: parseIntInRange('COMMAND_COOLDOWN_MS', env.COMMAND_COOLDOWN_MS, 2500, 1000, 30000),
      commandTtlSec: parseIntInRange('COMMAND_TTL_SEC', env.COMMAND_TTL_SEC, 15, 5, 60),
      ackTimeoutMs: parseIntInRange('COMMAND_ACK_TIMEOUT_MS', env.COMMAND_ACK_TIMEOUT_MS, 8000, 2000, 30000),
    },
    heartbeat: {
      timeoutMs: parseIntInRange('DEVICE_HEARTBEAT_TIMEOUT_MS', env.DEVICE_HEARTBEAT_TIMEOUT_MS, 3000, 500, 120000),
      checkIntervalMs: parseIntInRange('DEVICE_HEARTBEAT_CHECK_MS', env.DEVICE_HEARTBEAT_CHECK_MS, 500, 100, 10000),
    },
    mqtt: {
      url: (env.MQTT_URL || 'mqtt://127.0.0.1:1883').trim(),
      clientId: (env.MQTT_CLIENT_ID || `pc-power-backend-${crypto.randomBytes(3).toString('hex')}`).trim(),
      username: env.MQTT_USERNAME || undefined,
      password: env.MQTT_PASSWORD || undefined,
      ca: mqttCaCert,
      rejectUnauthorized: parseBool(env.MQTT_REJECT_UNAUTHORIZED, true),
    },
    crypto: {
      mqttKeyId: (env.MQTT_KEY_ID || 'm1').trim(),
      mqttKey: mqttKey.buffer,
      appKeyId: (env.APP_KEY_ID || 'a1').trim(),
      appKey: appKey.buffer,
    },
    auth: {
      jwtSecret,
      jwtAccessTtlMs: parseIntInRange('JWT_ACCESS_TTL_MS', env.JWT_ACCESS_TTL_MS, 3600000, 1000, 7 * 86400000),
      sessionTtlMs: parseIntInRange('SESSION_TTL_MS', env.SESSION_TTL_MS, 30 * 86400000, 60000, 365 * 86400000),
      sessionStorePath,
      loginMaxAttempts: parseIntInRange('LOGIN_MAX_ATTEMPTS', env.LOGIN_MAX_ATTEMPTS, 5, 1, 50),
      loginWindowMs: parseIntInRange('LOGIN_WINDOW_MS', env.LOGIN_WINDOW_MS, 60000, 10000, 3600000),
      loginLockoutMs: parseIntInRange('LOGIN_LOCKOUT_MS', env.LOGIN_LOCKOUT_MS, 300000, 10000, 3600000),
      apiMaxClockSkewMs: parseIntInRange('API_MAX_CLOCK_SKEW_MS', env.API_MAX_CLOCK_SKEW_MS, 60000, 5000, 300000),
    },
    ws: {
      authTimeoutMs: parseIntInRange('WS_AUTH_TIMEOUT_MS', env.WS_AUTH_TIMEOUT_MS, 8000, 1000, 30000),
      pingIntervalMs: parseIntInRange('WS_PING_INTERVAL_MS', env.WS_PING_INTERVAL_MS, 20000, 5000, 120000),
    },
    ldrDefaults: {
      onThreshold: parseIntInRange('LDR_ON_THRESHOLD', env.LDR_ON_THRESHOLD, 650, 0, 1023),
      offThreshold: parseIntInRange('LDR_OFF_THRESHOLD', env.LDR_OFF_THRESHOLD, 450, 0, 1023),
    },
    warnings,
  };
}
