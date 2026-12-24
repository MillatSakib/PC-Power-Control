import EventEmitter from 'node:events';
import fs from 'node:fs';
import path from 'node:path';

export class PreferencesService extends EventEmitter {
  constructor(config) {
    super();
    this.config = config;
    /** @type {Map<string, { pulseDurationMs: number, restartDurationMs: number, forceShutdownDurationMs: number, safetyConfirmEnabled: boolean, upsAlertsEnabled: boolean, updatedAt: number }>} */
    this.prefsByUser = new Map();
    this._load();
  }

  _defaultPreferences() {
    return {
      pulseDurationMs: this.config.relay.defaultDurationMs,
      restartDurationMs: this.config.relay.defaultDurationMs,
      forceShutdownDurationMs: this.config.relay.forceShutdownDefaultMs ?? 6000,
      safetyConfirmEnabled: false,
      upsAlertsEnabled: false,
      updatedAt: 0,
    };
  }

  _normalize(raw, base = this._defaultPreferences()) {
    const {
      minDurationMs,
      maxDurationMs,
      forceShutdownMinMs = 4000,
      forceShutdownMaxMs = 8000,
    } = this.config.relay;
    let pulseDurationMs = base.pulseDurationMs;
    if (raw?.pulseDurationMs !== undefined) {
      const parsed = Number(raw.pulseDurationMs);
      if (Number.isFinite(parsed)) {
        pulseDurationMs = Math.max(minDurationMs, Math.min(maxDurationMs, Math.round(parsed)));
      }
    }

    let restartDurationMs = base.restartDurationMs;
    if (raw?.restartDurationMs !== undefined) {
      const parsed = Number(raw.restartDurationMs);
      if (Number.isFinite(parsed)) {
        restartDurationMs = Math.max(minDurationMs, Math.min(maxDurationMs, Math.round(parsed)));
      }
    }

    let forceShutdownDurationMs = base.forceShutdownDurationMs;
    if (raw?.forceShutdownDurationMs !== undefined) {
      const parsed = Number(raw.forceShutdownDurationMs);
      if (Number.isFinite(parsed)) {
        forceShutdownDurationMs = Math.max(
          forceShutdownMinMs,
          Math.min(forceShutdownMaxMs, Math.round(parsed))
        );
      }
    }

    let safetyConfirmEnabled = base.safetyConfirmEnabled;
    if (typeof raw?.safetyConfirmEnabled === 'boolean') {
      safetyConfirmEnabled = raw.safetyConfirmEnabled;
    }

    let upsAlertsEnabled = base.upsAlertsEnabled;
    if (typeof raw?.upsAlertsEnabled === 'boolean') {
      upsAlertsEnabled = raw.upsAlertsEnabled;
    }

    const updatedAt = Number.isFinite(raw?.updatedAt) ? Number(raw.updatedAt) : base.updatedAt;
    return { pulseDurationMs, restartDurationMs, forceShutdownDurationMs, safetyConfirmEnabled, upsAlertsEnabled, updatedAt };
  }

  _load() {
    const storePath = this.config.preferencesStorePath;
    if (!storePath || !fs.existsSync(storePath)) return;

    try {
      const raw = JSON.parse(fs.readFileSync(storePath, 'utf8'));
      if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return;

      for (const [username, entry] of Object.entries(raw)) {
        if (!username || !entry || typeof entry !== 'object') continue;
        this.prefsByUser.set(username, this._normalize(entry));
      }
    } catch (err) {
      console.warn('[PREFS] Could not load persisted preferences:', err.message);
    }
  }

  _persist() {
    const storePath = this.config.preferencesStorePath;
    if (!storePath) return;

    try {
      fs.mkdirSync(path.dirname(storePath), { recursive: true });
      const data = Object.fromEntries(this.prefsByUser.entries());
      const tmpPath = `${storePath}.${process.pid}.tmp`;
      fs.writeFileSync(tmpPath, JSON.stringify(data, null, 2), { mode: 0o600 });
      fs.renameSync(tmpPath, storePath);
    } catch (err) {
      console.warn('[PREFS] Could not persist preferences:', err.message);
    }
  }

  get(username) {
    const existing = this.prefsByUser.get(username);
    return existing ? { ...existing } : this._defaultPreferences();
  }

  update(username, patch = {}) {
    const current = this.get(username);
    const next = this._normalize(
      {
        pulseDurationMs: patch.pulseDurationMs,
        restartDurationMs: patch.restartDurationMs,
        forceShutdownDurationMs: patch.forceShutdownDurationMs,
        safetyConfirmEnabled: patch.safetyConfirmEnabled,
        upsAlertsEnabled: patch.upsAlertsEnabled,
        updatedAt: Date.now(),
      },
      current
    );

    this.prefsByUser.set(username, next);
    this._persist();
    this.emit('preferences_change', { username, preferences: { ...next } });
    return { ...next };
  }
}
