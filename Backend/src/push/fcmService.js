import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { encryptEnvelope } from '../crypto/envelope.js';

export const FCM_ALERT_AAD = 'fcm|s2c|alert';
const OAUTH_SCOPE = 'https://www.googleapis.com/auth/firebase.messaging';
const MAX_TOKENS_PER_USER = 5;

function base64Url(input) {
  return Buffer.from(input)
    .toString('base64')
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/g, '');
}

/**
 * Dependency-free Firebase Cloud Messaging (HTTP v1) sender using a service account JSON.
 * Sends ONLY AES-256-GCM encrypted high-priority data-only wake-up payloads so Google never
 * sees plaintext alert content, and silently disables itself when no credentials are configured.
 */
export class FcmService {
  constructor(config, preferencesService, logger = console, options = {}) {
    this.config = config;
    this.preferencesService = preferencesService;
    this.logger = logger;
    this.fetchImpl = options.fetchImpl || globalThis.fetch;
    /** @type {Map<string, Array<{ token: string, updatedAt: number }>>} */
    this.tokensByUser = new Map();
    this.serviceAccount = null;
    this.cachedAccessToken = null;
    this.cachedAccessTokenExpiresAt = 0;

    this._loadTokens();
    this._loadServiceAccount();
  }

  isEnabled() {
    return Boolean(this.serviceAccount?.project_id && this.serviceAccount?.client_email && this.serviceAccount?.private_key);
  }

  _loadServiceAccount() {
    const rawPath = this.config.fcm?.serviceAccountPath;
    if (!rawPath) return;

    const resolved = path.resolve(process.cwd(), rawPath);
    if (!fs.existsSync(resolved)) {
      this.logger.warn(`[FCM] Service account file not found at ${resolved}; FCM wake-up disabled.`);
      return;
    }

    try {
      const parsed = JSON.parse(fs.readFileSync(resolved, 'utf8'));
      if (!parsed.project_id || !parsed.client_email || !parsed.private_key) {
        this.logger.warn('[FCM] Invalid Firebase service account JSON (missing project_id/client_email/private_key).');
        return;
      }
      this.serviceAccount = parsed;
      this.logger.log(`[FCM] Enabled high-priority wake-up push for project "${parsed.project_id}".`);
    } catch (err) {
      this.logger.warn('[FCM] Failed to load Firebase service account JSON:', err?.message || err);
    }
  }

  _loadTokens() {
    const storePath = this.config.pushTokensStorePath;
    if (!storePath || !fs.existsSync(storePath)) return;
    try {
      const raw = JSON.parse(fs.readFileSync(storePath, 'utf8'));
      if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return;
      for (const [username, list] of Object.entries(raw)) {
        if (!username || !Array.isArray(list)) continue;
        const clean = list
          .filter((entry) => entry && typeof entry.token === 'string' && entry.token.length >= 20)
          .slice(0, MAX_TOKENS_PER_USER)
          .map((entry) => ({
            token: entry.token,
            updatedAt: Number.isFinite(entry.updatedAt) ? Number(entry.updatedAt) : Date.now(),
          }));
        if (clean.length > 0) {
          this.tokensByUser.set(username, clean);
        }
      }
    } catch (err) {
      this.logger.warn('[FCM] Failed to load push tokens store:', err?.message || err);
    }
  }

  _persistTokens() {
    const storePath = this.config.pushTokensStorePath;
    if (!storePath) return;
    try {
      const dir = path.dirname(storePath);
      fs.mkdirSync(dir, { recursive: true });
      const obj = {};
      for (const [username, list] of this.tokensByUser.entries()) {
        if (list.length > 0) obj[username] = list;
      }
      const tmp = `${storePath}.tmp`;
      fs.writeFileSync(tmp, JSON.stringify(obj, null, 2), { mode: 0o600 });
      fs.renameSync(tmp, storePath);
    } catch (err) {
      this.logger.warn('[FCM] Failed to persist push tokens store:', err?.message || err);
    }
  }

  registerToken(username, rawToken) {
    const token = typeof rawToken === 'string' ? rawToken.trim() : '';
    if (!username || token.length < 20 || token.length > 4096) {
      return { ok: false, status: 400, code: 'INVALID_TOKEN', message: 'A valid FCM device token is required.' };
    }
    const existing = this.tokensByUser.get(username) || [];
    const filtered = existing.filter((entry) => entry.token !== token);
    filtered.unshift({ token, updatedAt: Date.now() });
    this.tokensByUser.set(username, filtered.slice(0, MAX_TOKENS_PER_USER));
    this._persistTokens();
    return { ok: true, count: this.tokensByUser.get(username).length };
  }

  unregisterToken(username, rawToken) {
    const token = typeof rawToken === 'string' ? rawToken.trim() : '';
    if (!username || !token) return { ok: true };
    const existing = this.tokensByUser.get(username) || [];
    const next = existing.filter((entry) => entry.token !== token);
    if (next.length !== existing.length) {
      if (next.length > 0) {
        this.tokensByUser.set(username, next);
      } else {
        this.tokensByUser.delete(username);
      }
      this._persistTokens();
    }
    return { ok: true };
  }

  getTokens(username) {
    return (this.tokensByUser.get(username) || []).map((entry) => entry.token);
  }

  _isEventEnabledForUser(username, alert) {
    if (alert.simulated) {
      return !alert.username || username === alert.username;
    }
    const prefs = this.preferencesService ? this.preferencesService.get(username) : null;
    if (!prefs?.upsAlertsEnabled) return false;
    switch (alert.event) {
      case 'POWER_OUTAGE':
        return prefs.alertPowerOutageEnabled !== false;
      case 'BATTERY_LOW':
        return prefs.alertBatteryLowEnabled !== false;
      case 'PC_OFF':
        return prefs.alertPcOffEnabled !== false;
      default:
        return true;
    }
  }

  async _getAccessToken() {
    const nowSec = Math.floor(Date.now() / 1000);
    if (this.cachedAccessToken && nowSec < this.cachedAccessTokenExpiresAt - 60) {
      return this.cachedAccessToken;
    }

    const sa = this.serviceAccount;
    const header = base64Url(JSON.stringify({ alg: 'RS256', typ: 'JWT' }));
    const claims = base64Url(
      JSON.stringify({
        iss: sa.client_email,
        scope: OAUTH_SCOPE,
        aud: sa.token_uri || 'https://oauth2.googleapis.com/token',
        iat: nowSec,
        exp: nowSec + 3600,
      })
    );
    const signingInput = `${header}.${claims}`;
    const signer = crypto.createSign('RSA-SHA256');
    signer.update(signingInput);
    const signature = base64Url(signer.sign(sa.private_key));
    const assertion = `${signingInput}.${signature}`;

    const tokenUri = sa.token_uri || 'https://oauth2.googleapis.com/token';
    const res = await this.fetchImpl(tokenUri, {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body: new URLSearchParams({
        grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
        assertion,
      }).toString(),
    });
    if (!res.ok) {
      const body = await res.text().catch(() => '');
      throw new Error(`OAuth2 token request failed (${res.status}): ${body.slice(0, 200)}`);
    }
    const data = await res.json();
    if (!data?.access_token) {
      throw new Error('OAuth2 response missing access_token.');
    }
    this.cachedAccessToken = data.access_token;
    this.cachedAccessTokenExpiresAt = nowSec + (Number(data.expires_in) || 3600);
    return this.cachedAccessToken;
  }

  async sendUpsAlert(alert) {
    if (!this.isEnabled() || !alert) return { sent: 0, skipped: true };

    const targets = [];
    for (const [username, entries] of this.tokensByUser.entries()) {
      if (!this._isEventEnabledForUser(username, alert)) continue;
      for (const entry of entries) {
        targets.push({ username, token: entry.token });
      }
    }
    if (targets.length === 0) return { sent: 0, skipped: false };

    let accessToken;
    try {
      accessToken = await this._getAccessToken();
    } catch (err) {
      this.logger.warn('[FCM] Failed to get OAuth2 token:', err?.message || err);
      return { sent: 0, error: err?.message || 'oauth_failed' };
    }

    const encryptedEnvelope = encryptEnvelope({
      payload: { type: 'ups_alert', alert, ts: Date.now() },
      key: this.config.crypto.appKey,
      keyId: this.config.crypto.appKeyId,
      aad: FCM_ALERT_AAD,
    });
    const serializedEnvelope = JSON.stringify(encryptedEnvelope);
    const endpoint = `https://fcm.googleapis.com/v1/projects/${this.serviceAccount.project_id}/messages:send`;

    let sent = 0;
    await Promise.all(
      targets.map(async ({ username, token }) => {
        try {
          const res = await this.fetchImpl(endpoint, {
            method: 'POST',
            headers: {
              Authorization: `Bearer ${accessToken}`,
              'Content-Type': 'application/json',
            },
            body: JSON.stringify({
              message: {
                token,
                data: { env: serializedEnvelope },
                android: {
                  priority: 'HIGH',
                  ttl: '60s',
                },
              },
            }),
          });
          if (res.ok) {
            sent += 1;
            return;
          }
          const body = await res.text().catch(() => '');
          if (res.status === 404 || body.includes('UNREGISTERED') || body.includes('INVALID_ARGUMENT')) {
            this.unregisterToken(username, token);
            this.logger.log(`[FCM] Removed stale device token for ${username}.`);
          } else {
            this.logger.warn(`[FCM] Send failed (${res.status}): ${body.slice(0, 200)}`);
          }
        } catch (err) {
          this.logger.warn('[FCM] Send error:', err?.message || err);
        }
      })
    );
    return { sent, skipped: false };
  }
}
