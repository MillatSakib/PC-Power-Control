import crypto from 'node:crypto';
import EventEmitter from 'node:events';

const MAX_COMMAND_HISTORY = 30;
const MAX_IDEMPOTENCY_CACHE = 500;
const TERMINAL_STATES = new Set(['completed', 'rejected', 'expired', 'duplicate', 'busy', 'timeout', 'failed']);
const PC_OFF_MANUAL_GRACE_MS = 2 * 60 * 1000;
const UPS_ALERT_DEDUP_MS = 60 * 1000;
const UPS_ALERT_META = {
  POWER_OUTAGE: {
    label: 'Electricity Disconnected',
    detail: 'Mains power lost — UPS switched to battery.',
    defaultPulseMs: 10000,
  },
  BATTERY_LOW: {
    label: 'UPS Battery Low',
    detail: 'UPS charge is critically low — save your work immediately.',
    defaultPulseMs: 2000,
  },
  PC_OFF: {
    label: 'PC Turned OFF',
    detail: 'PC power LED switched from ON to OFF unexpectedly.',
    defaultPulseMs: null,
  },
};

export class DeviceService extends EventEmitter {
  constructor(config) {
    super();
    this.config = config;
    this.backendSessionId = `b_${crypto.randomBytes(8).toString('hex')}`;
    this.commandSeq = 0;

    this.state = {
      deviceId: config.deviceId,
      online: false,
      pcState: 'UNKNOWN',
      ldrRaw: null,
      ldrOnThreshold: config.ldrDefaults.onThreshold,
      ldrOffThreshold: config.ldrDefaults.offThreshold,
      relayActive: false,
      ntpSynced: false,
      apActive: false,
      apSec: 0,
      autoShutdownEnabled: true,
      autoShutdownSec: 0,
      rssi: null,
      uptimeSec: null,
      freeHeap: null,
      bootId: null,
      lastSeenAt: null,
      lastTelemetryAt: null,
      offlineReason: 'never_connected',
      cooldownUntil: 0,
      activeCommandId: null,
      lastCommand: null,
    };

    /** @type {Array<object>} */
    this.commandHistory = [];
    /** @type {Map<string, object>} */
    this.commandsById = new Map();
    /** @type {Map<string, string>} */
    this.commandIdByIdempotencyKey = new Map();
    /** @type {Map<string, NodeJS.Timeout>} */
    this.ackTimers = new Map();
    /** @type {number} */
    this.pcOffSuppressUntil = 0;
    /** @type {Map<string, number>} */
    this.lastUpsAlertAt = new Map();

    // Intelligent heartbeat watchdog: detects silent unplug/Wi-Fi loss within ~3s instead of waiting for LWT.
    this.heartbeatTimeoutMs = config.heartbeat?.timeoutMs ?? 3000;
    const checkIntervalMs = config.heartbeat?.checkIntervalMs ?? 500;
    this.heartbeatTimer = setInterval(() => this._checkHeartbeat(), checkIntervalMs);
    this.heartbeatTimer.unref?.();
  }

  getSnapshot() {
    const now = Date.now();
    return {
      ...this.state,
      cooldownRemainingMs: Math.max(0, this.state.cooldownUntil - now),
      commandInProgress: Boolean(this.state.activeCommandId),
      relayMinDurationMs: this.config.relay.minDurationMs,
      relayMaxDurationMs: this.config.relay.maxDurationMs,
      relayDefaultDurationMs: this.config.relay.defaultDurationMs,
      forceShutdownMinMs: this.config.relay.forceShutdownMinMs ?? 4000,
      forceShutdownMaxMs: this.config.relay.forceShutdownMaxMs ?? 8000,
      forceShutdownDefaultMs: this.config.relay.forceShutdownDefaultMs ?? 6000,
      heartbeatTimeoutMs: this.heartbeatTimeoutMs,
      serverTime: now,
    };
  }

  _isHeartbeatStale(now = Date.now()) {
    if (!this.state.online) return false;
    if (!this.state.lastSeenAt) return true;
    return now - this.state.lastSeenAt > this.heartbeatTimeoutMs;
  }

  _checkHeartbeat() {
    if (this._isHeartbeatStale()) {
      this._markOffline('heartbeat_timeout');
    }
  }

  /**
   * Transitions device offline, clears all stale live telemetry/sensor metrics,
   * fails any in-flight command immediately, and broadcasts the update via WebSocket.
   */
  _markOffline(reason = 'disconnected') {
    const wasOnline = this.state.online;
    const hadLiveMetrics =
      this.state.pcState !== 'UNKNOWN' ||
      this.state.ldrRaw !== null ||
      this.state.rssi !== null ||
      this.state.uptimeSec !== null ||
      this.state.freeHeap !== null ||
      this.state.ntpSynced ||
      this.state.apActive ||
      this.state.autoShutdownSec > 0 ||
      this.state.relayActive;

    this.state.online = false;
    this.state.offlineReason = reason;
    this.state.pcState = 'UNKNOWN';
    this.state.ldrRaw = null;
    this.state.relayActive = false;
    this.state.ntpSynced = false;
    this.state.apActive = false;
    this.state.apSec = 0;
    this.state.autoShutdownSec = 0;
    this.state.rssi = null;
    this.state.uptimeSec = null;
    this.state.freeHeap = null;

    if (this.state.activeCommandId) {
      const msg =
        reason === 'heartbeat_timeout'
          ? 'Controller went offline (no heartbeat).'
          : 'Device went offline during command.';
      this._finalizeCommand(this.state.activeCommandId, 'failed', msg);
    }

    if (wasOnline || hadLiveMetrics) {
      this._emitState();
    }
  }

  getCommandHistory() {
    return this.commandHistory.slice(0, 20);
  }

  _emitState() {
    this.emit('state_change', this.getSnapshot());
  }

  _emitCommand(record) {
    this.emit('command_update', { ...record });
  }

  _clearAckTimer(commandId) {
    const timer = this.ackTimers.get(commandId);
    if (timer) {
      clearTimeout(timer);
      this.ackTimers.delete(commandId);
    }
  }

  handleDeviceStatus(payload) {
    const now = Date.now();
    const event = String(payload?.event || '').toLowerCase();
    const bootId = typeof payload?.bootId === 'string' && payload.bootId.length <= 64 ? payload.bootId : null;

    if (event === 'online') {
      this.state.online = true;
      this.state.bootId = bootId || this.state.bootId;
      this.state.offlineReason = null;
      this.state.lastSeenAt = now;
      if (typeof payload?.ntpSynced === 'boolean') this.state.ntpSynced = payload.ntpSynced;
      if (typeof payload?.relayActive === 'boolean') this.state.relayActive = payload.relayActive;
      this._emitState();
      return;
    }

    if (event === 'offline') {
      // Ignore delayed LWT from a previous connection if device already rebooted/reconnected.
      if (this.state.bootId && bootId && bootId !== this.state.bootId) {
        return;
      }
      const reason = typeof payload?.reason === 'string' ? payload.reason : 'disconnected';
      this._markOffline(reason);
    }
  }

  emitUpsAlert(event, { pulseMs = null, simulated = false, username = null } = {}) {
    const normalized = String(event || '').toUpperCase();
    const meta = UPS_ALERT_META[normalized];
    if (!meta) {
      return { ok: false, status: 400, code: 'INVALID_ALERT_EVENT', message: 'Event must be POWER_OUTAGE, BATTERY_LOW, or PC_OFF.' };
    }
    const now = Date.now();
    if (!simulated) {
      const prevAt = this.lastUpsAlertAt.get(normalized) || 0;
      if (now - prevAt < UPS_ALERT_DEDUP_MS) {
        return { ok: true, deduplicated: true };
      }
      this.lastUpsAlertAt.set(normalized, now);
    }
    const alert = {
      id: `u_${crypto.randomBytes(8).toString('hex')}`,
      event: normalized,
      label: meta.label,
      detail: meta.detail,
      pulseMs: Number.isFinite(pulseMs) ? Math.round(pulseMs) : meta.defaultPulseMs,
      simulated: Boolean(simulated),
      username: username || null,
      ts: now,
    };
    this.emit('ups_alert', alert);
    return { ok: true, deduplicated: false, alert };
  }

  handleDeviceTelemetry(payload) {
    const now = Date.now();
    const prevPcState = this.state.pcState;
    this.state.online = true;
    this.state.offlineReason = null;
    this.state.lastSeenAt = now;
    this.state.lastTelemetryAt = now;

    if (typeof payload?.bootId === 'string' && payload.bootId.length > 0 && payload.bootId.length <= 64) {
      this.state.bootId = payload.bootId;
    }

    const pcState = String(payload?.pcState || '').toUpperCase();
    if (pcState === 'ON' || pcState === 'OFF' || pcState === 'UNKNOWN') {
      this.state.pcState = pcState;
    }

    if (Number.isFinite(payload?.ldrRaw)) {
      this.state.ldrRaw = Math.max(0, Math.min(1023, Math.round(payload.ldrRaw)));
    }
    if (Number.isFinite(payload?.ldrOnThreshold)) {
      this.state.ldrOnThreshold = Math.max(0, Math.min(1023, Math.round(payload.ldrOnThreshold)));
    }
    if (Number.isFinite(payload?.ldrOffThreshold)) {
      this.state.ldrOffThreshold = Math.max(0, Math.min(1023, Math.round(payload.ldrOffThreshold)));
    }
    if (typeof payload?.relayActive === 'boolean') {
      this.state.relayActive = payload.relayActive;
    }
    if (typeof payload?.ntpSynced === 'boolean') {
      this.state.ntpSynced = payload.ntpSynced;
    }
    if (typeof payload?.apActive === 'boolean') {
      this.state.apActive = payload.apActive;
    }
    if (Number.isFinite(payload?.apSec)) {
      this.state.apSec = Math.max(0, Math.floor(payload.apSec));
    }
    if (typeof payload?.autoShutdownEnabled === 'boolean') {
      this.state.autoShutdownEnabled = payload.autoShutdownEnabled;
    }
    if (Number.isFinite(payload?.autoShutdownSec)) {
      this.state.autoShutdownSec = Math.max(0, Math.floor(payload.autoShutdownSec));
    }
    if (Number.isFinite(payload?.rssi)) {
      this.state.rssi = Math.round(payload.rssi);
    }
    if (Number.isFinite(payload?.uptimeSec)) {
      this.state.uptimeSec = Math.max(0, Math.floor(payload.uptimeSec));
    }
    if (Number.isFinite(payload?.freeHeap)) {
      this.state.freeHeap = Math.max(0, Math.floor(payload.freeHeap));
    }

    this._emitState();

    // Forward Controller UPS digital-input alert flags (10s -> POWER_OUTAGE, 2s -> BATTERY_LOW).
    // Check AUTO_SHUTDOWN BEFORE ON->OFF transition so same-packet shutdown never emits false PC_OFF.
    if (typeof payload?.upsEvent === 'string' && payload.upsEvent.trim().length > 0) {
      const evt = payload.upsEvent.trim().toUpperCase();
      if (evt === 'AUTO_SHUTDOWN') {
        this.pcOffSuppressUntil = now + PC_OFF_MANUAL_GRACE_MS;
      } else {
        this.emitUpsAlert(evt, {
          pulseMs: Number.isFinite(payload?.upsPulseMs) ? Number(payload.upsPulseMs) : null,
        });
      }
    }

    // Auto-alert if PC unexpectedly drops from ON -> OFF outside manual/auto-shutdown grace window.
    if (prevPcState === 'ON' && this.state.pcState === 'OFF' && now >= this.pcOffSuppressUntil) {
      this.emitUpsAlert('PC_OFF');
    }
  }

  handleDeviceAck(payload) {
    const commandId = typeof payload?.cmdId === 'string' ? payload.cmdId : '';
    const record = this.commandsById.get(commandId);
    if (!record) return;

    const now = Date.now();
    const ackStatus = String(payload?.status || '').toLowerCase();
    const message = typeof payload?.message === 'string' ? payload.message.slice(0, 200) : undefined;

    if (ackStatus === 'started') {
      record.status = 'relay_active';
      record.startedAt = now;
      this.state.relayActive = true;
      this.state.lastSeenAt = now;
      this.state.online = true;
      this._emitCommand(record);
      this._emitState();
      return;
    }

    if (TERMINAL_STATES.has(ackStatus)) {
      this.state.lastSeenAt = now;
      this.state.online = true;
      if (record.action === 'POWER_PULSE' || record.action === 'FORCE_SHUTDOWN' || record.action === 'RESTART') {
        this.state.relayActive = false;
      }
      this._finalizeCommand(commandId, ackStatus, message || record.error);
      this._emitState();
    }
  }

  _finalizeCommand(commandId, status, message = null) {
    const record = this.commandsById.get(commandId);
    if (!record) return;

    this._clearAckTimer(commandId);
    if (TERMINAL_STATES.has(record.status)) return;

    record.status = status;
    record.ackAt = Date.now();
    if (status === 'completed') {
      record.error = null;
    } else if (message) {
      record.error = message;
    }

    if (this.state.activeCommandId === commandId) {
      this.state.activeCommandId = null;
    }
    this.state.lastCommand = { ...record };
    this._emitCommand(record);
  }

  _clampDuration(requested, action = 'POWER_PULSE') {
    if (action === 'FORCE_SHUTDOWN') {
      const min = this.config.relay.forceShutdownMinMs ?? 4000;
      const max = this.config.relay.forceShutdownMaxMs ?? 8000;
      const def = this.config.relay.forceShutdownDefaultMs ?? 6000;
      if (requested === undefined || requested === null) return def;
      const numeric = Number(requested);
      if (!Number.isFinite(numeric)) return def;
      return Math.max(min, Math.min(max, Math.round(numeric)));
    }
    const { minDurationMs, maxDurationMs, defaultDurationMs } = this.config.relay;
    if (requested === undefined || requested === null) return defaultDurationMs;
    const numeric = Number(requested);
    if (!Number.isFinite(numeric)) return defaultDurationMs;
    return Math.max(minDurationMs, Math.min(maxDurationMs, Math.round(numeric)));
  }

  /**
   * Triggers a single, idempotent, exactly-once power pulse command (500-700 ms).
   */
  async triggerPowerPulse({ username, idempotencyKey, durationMs, publishCommand }) {
    return this.triggerPowerCommand({
      username,
      idempotencyKey,
      action: 'POWER_PULSE',
      durationMs,
      publishCommand,
    });
  }

  /**
   * Triggers a single, idempotent, exactly-once force shutdown command (4000-8000 ms).
   */
  async triggerForceShutdown({ username, idempotencyKey, durationMs, publishCommand }) {
    return this.triggerPowerCommand({
      username,
      idempotencyKey,
      action: 'FORCE_SHUTDOWN',
      durationMs,
      publishCommand,
    });
  }

  /**
   * Triggers a single, idempotent, exactly-once restart relay command (500-700 ms).
   */
  async triggerRestart({ username, idempotencyKey, durationMs, publishCommand }) {
    return this.triggerPowerCommand({
      username,
      idempotencyKey,
      action: 'RESTART',
      durationMs,
      publishCommand,
    });
  }

  /**
   * Triggers a single, idempotent, exactly-once relay command via the provided publish callback.
   */
  async triggerPowerCommand({ username, idempotencyKey, action = 'POWER_PULSE', durationMs, publishCommand }) {
    const now = Date.now();
    if (action !== 'POWER_PULSE' && action !== 'FORCE_SHUTDOWN' && action !== 'RESTART') {
      return {
        ok: false,
        status: 400,
        code: 'INVALID_ACTION',
        message: 'Unsupported relay action.',
      };
    }

    if (typeof idempotencyKey !== 'string' || idempotencyKey.length < 8 || idempotencyKey.length > 96) {
      return {
        ok: false,
        status: 400,
        code: 'INVALID_IDEMPOTENCY_KEY',
        message: 'A unique idempotencyKey (8-96 chars) is required for every power click.',
      };
    }

    // Exact idempotency: retrying the same click NEVER sends a second MQTT command.
    const existingId = this.commandIdByIdempotencyKey.get(idempotencyKey);
    if (existingId) {
      const existing = this.commandsById.get(existingId);
      if (existing) {
        return {
          ok: true,
          deduplicated: true,
          command: { ...existing },
        };
      }
    }

    // Pre-flight freshness check so clicking right after a drop rejects immediately instead of hanging.
    if (this._isHeartbeatStale(now)) {
      this._markOffline('heartbeat_timeout');
    }

    if (!this.state.online) {
      return {
        ok: false,
        status: 503,
        code: 'DEVICE_OFFLINE',
        message: 'Controller is currently offline. Power button is disabled.',
      };
    }

    if (!this.state.bootId) {
      return {
        ok: false,
        status: 503,
        code: 'DEVICE_INITIALIZING',
        message: 'Controller has not completed session handshake yet. Wait a moment.',
      };
    }

    if (this.state.activeCommandId) {
      return {
        ok: false,
        status: 409,
        code: 'COMMAND_IN_PROGRESS',
        message: 'A power button command is already in progress.',
      };
    }

    if (now < this.state.cooldownUntil) {
      const retryAfterMs = this.state.cooldownUntil - now;
      return {
        ok: false,
        status: 429,
        code: 'COOLDOWN_ACTIVE',
        message: `Please wait ${Math.ceil(retryAfterMs / 1000)}s before pressing again.`,
        retryAfterMs,
      };
    }

    const clampedDurationMs = this._clampDuration(durationMs, action);
    const cmdId = `c_${crypto.randomBytes(12).toString('hex')}`;
    this.commandSeq += 1;

    const record = {
      cmdId,
      idempotencyKey,
      action,
      durationMs: clampedDurationMs,
      triggeredBy: username,
      status: 'publishing',
      createdAt: now,
      startedAt: null,
      ackAt: null,
      error: null,
    };

    const mqttCommand = {
      cmdId,
      action,
      durationMs: clampedDurationMs,
      ts: Math.floor(now / 1000),
      ttlSec: this.config.relay.commandTtlSec,
      bootId: this.state.bootId,
      sessionId: this.backendSessionId,
      seq: this.commandSeq,
    };

    // Reserve lock, manual-action PC_OFF grace window, and idempotency slot BEFORE async publish.
    this.state.activeCommandId = cmdId;
    this.state.cooldownUntil = now + clampedDurationMs + this.config.relay.cooldownMs;
    this.pcOffSuppressUntil = now + PC_OFF_MANUAL_GRACE_MS;
    this.commandsById.set(cmdId, record);
    this.commandIdByIdempotencyKey.set(idempotencyKey, cmdId);
    this.commandHistory.unshift(record);
    this.state.lastCommand = { ...record };

    if (this.commandHistory.length > MAX_COMMAND_HISTORY) {
      const removed = this.commandHistory.pop();
      if (removed && removed.cmdId !== this.state.activeCommandId) {
        this.commandsById.delete(removed.cmdId);
      }
    }
    if (this.commandIdByIdempotencyKey.size > MAX_IDEMPOTENCY_CACHE) {
      const oldestKey = this.commandIdByIdempotencyKey.keys().next().value;
      if (oldestKey) this.commandIdByIdempotencyKey.delete(oldestKey);
    }

    this._emitCommand(record);
    this._emitState();

    // Expand ACK timeout for long force-shutdown holds so valid 4-8s pulses never time out mid-hold.
    const ackTimeoutMs =
      action === 'FORCE_SHUTDOWN'
        ? clampedDurationMs + this.config.relay.ackTimeoutMs
        : this.config.relay.ackTimeoutMs;
    const ackTimer = setTimeout(() => {
      this._finalizeCommand(cmdId, 'timeout', 'Timed out waiting for Controller confirmation.');
      if (this._isHeartbeatStale()) {
        this._markOffline('heartbeat_timeout');
      } else {
        this._emitState();
      }
    }, ackTimeoutMs);
    ackTimer.unref?.();
    this.ackTimers.set(cmdId, ackTimer);

    try {
      await publishCommand(mqttCommand);
      if (record.status === 'publishing') {
        record.status = 'awaiting_device';
        this.state.lastCommand = { ...record };
        this._emitCommand(record);
        this._emitState();
      }
      return {
        ok: true,
        deduplicated: false,
        command: { ...record },
      };
    } catch (err) {
      // Broker never accepted the command, so reset cooldown to allow immediate retry after reconnect.
      this.state.cooldownUntil = Date.now();
      this._finalizeCommand(cmdId, 'failed', err?.message || 'MQTT publish failed.');
      this._emitState();
      return {
        ok: false,
        status: 502,
        code: 'MQTT_PUBLISH_FAILED',
        message: 'Failed to deliver command to MQTT broker.',
      };
    }
  }

  /**
   * Sends a remote auto-shutdown preference update (SET_AUTO_SHUTDOWN)
   * without touching the relay mutex or cooldown timer.
   */
  async triggerSetAutoShutdown({ username, idempotencyKey, enabled, publishCommand }) {
    const now = Date.now();
    if (!this.state.online || !this.state.bootId) {
      return {
        ok: false,
        status: 503,
        code: 'DEVICE_OFFLINE',
        message: 'Controller is currently offline.',
      };
    }

    const desired = Boolean(enabled);
    const cmdId = `c_${crypto.randomBytes(12).toString('hex')}`;
    this.commandSeq += 1;

    const record = {
      cmdId,
      idempotencyKey: idempotencyKey || `srv_asd_${crypto.randomBytes(8).toString('hex')}`,
      action: 'SET_AUTO_SHUTDOWN',
      durationMs: desired ? 1 : 0,
      triggeredBy: username || 'system',
      status: 'publishing',
      createdAt: now,
      startedAt: null,
      ackAt: null,
      error: null,
    };

    const mqttCommand = {
      cmdId,
      action: 'SET_AUTO_SHUTDOWN',
      enabled: desired,
      ts: Math.floor(now / 1000),
      ttlSec: this.config.relay.commandTtlSec,
      bootId: this.state.bootId,
      sessionId: this.backendSessionId,
      seq: this.commandSeq,
    };

    this.commandsById.set(cmdId, record);
    this.state.autoShutdownEnabled = desired;

    try {
      await publishCommand(mqttCommand);
      record.status = 'awaiting_device';
      this._emitState();
      return { ok: true, command: { ...record } };
    } catch (err) {
      this._finalizeCommand(cmdId, 'failed', err?.message || 'MQTT publish failed.');
      return { ok: false, status: 502, code: 'MQTT_PUBLISH_FAILED', message: 'Failed to sync auto-shutdown to Controller.' };
    }
  }

  /**
   * Sends a remote hotspot management command (ENABLE_AP / RESET_AP / DISABLE_AP)
   * without touching the relay mutex or cooldown timer.
   */
  async triggerHotspotAction({ username, idempotencyKey, action, publishCommand }) {
    const now = Date.now();
    const allowed = new Set(['ENABLE_AP', 'RESET_AP', 'DISABLE_AP']);
    if (!allowed.has(action)) {
      return {
        ok: false,
        status: 400,
        code: 'INVALID_ACTION',
        message: 'Action must be ENABLE_AP, RESET_AP, or DISABLE_AP.',
      };
    }

    if (typeof idempotencyKey !== 'string' || idempotencyKey.length < 8 || idempotencyKey.length > 96) {
      return {
        ok: false,
        status: 400,
        code: 'INVALID_IDEMPOTENCY_KEY',
        message: 'A unique idempotencyKey (8-96 chars) is required.',
      };
    }

    const existingId = this.commandIdByIdempotencyKey.get(idempotencyKey);
    if (existingId) {
      const existing = this.commandsById.get(existingId);
      if (existing) {
        return { ok: true, deduplicated: true, command: { ...existing } };
      }
    }

    if (this._isHeartbeatStale(now)) {
      this._markOffline('heartbeat_timeout');
    }

    if (!this.state.online) {
      return {
        ok: false,
        status: 503,
        code: 'DEVICE_OFFLINE',
        message: 'Controller is currently offline.',
      };
    }

    if (!this.state.bootId) {
      return {
        ok: false,
        status: 503,
        code: 'DEVICE_INITIALIZING',
        message: 'Controller has not completed session handshake yet.',
      };
    }

    const cmdId = `c_${crypto.randomBytes(12).toString('hex')}`;
    this.commandSeq += 1;

    const record = {
      cmdId,
      idempotencyKey,
      action,
      durationMs: 0,
      triggeredBy: username,
      status: 'publishing',
      createdAt: now,
      startedAt: null,
      ackAt: null,
      error: null,
    };

    const mqttCommand = {
      cmdId,
      action,
      ts: Math.floor(now / 1000),
      ttlSec: this.config.relay.commandTtlSec,
      bootId: this.state.bootId,
      sessionId: this.backendSessionId,
      seq: this.commandSeq,
    };

    this.commandsById.set(cmdId, record);
    this.commandIdByIdempotencyKey.set(idempotencyKey, cmdId);
    this.commandHistory.unshift(record);
    if (this.commandHistory.length > MAX_COMMAND_HISTORY) {
      const removed = this.commandHistory.pop();
      if (removed && removed.cmdId !== this.state.activeCommandId) {
        this.commandsById.delete(removed.cmdId);
      }
    }
    if (this.commandIdByIdempotencyKey.size > MAX_IDEMPOTENCY_CACHE) {
      const oldestKey = this.commandIdByIdempotencyKey.keys().next().value;
      if (oldestKey) this.commandIdByIdempotencyKey.delete(oldestKey);
    }

    this._emitCommand(record);
    this._emitState();

    const ackTimer = setTimeout(() => {
      this._finalizeCommand(cmdId, 'timeout', 'Timed out waiting for Controller hotspot ACK.');
      if (this._isHeartbeatStale()) {
        this._markOffline('heartbeat_timeout');
      } else {
        this._emitState();
      }
    }, this.config.relay.ackTimeoutMs);
    ackTimer.unref?.();
    this.ackTimers.set(cmdId, ackTimer);

    try {
      await publishCommand(mqttCommand);
      if (record.status === 'publishing') {
        record.status = 'awaiting_device';
        this._emitCommand(record);
        this._emitState();
      }
      return { ok: true, deduplicated: false, command: { ...record } };
    } catch (err) {
      this._finalizeCommand(cmdId, 'failed', err?.message || 'MQTT publish failed.');
      this._emitState();
      return {
        ok: false,
        status: 502,
        code: 'MQTT_PUBLISH_FAILED',
        message: 'Failed to deliver hotspot command to MQTT broker.',
      };
    }
  }

  /**
   * Sends remote LDR threshold calibration (SET_LDR_THRESHOLDS) to be saved in
   * Controller EEPROM without touching the relay mutex or cooldown timer.
   */
  async triggerSetLdrThresholds({
    username,
    idempotencyKey,
    onThreshold,
    offThreshold,
    reset = false,
    publishCommand,
  }) {
    const now = Date.now();
    if (typeof idempotencyKey !== 'string' || idempotencyKey.length < 8 || idempotencyKey.length > 96) {
      return {
        ok: false,
        status: 400,
        code: 'INVALID_IDEMPOTENCY_KEY',
        message: 'A unique idempotencyKey (8-96 chars) is required.',
      };
    }

    const isReset = Boolean(reset);
    let parsedOn = null;
    let parsedOff = null;
    if (!isReset) {
      if (!Number.isInteger(onThreshold) || !Number.isInteger(offThreshold)) {
        return {
          ok: false,
          status: 400,
          code: 'INVALID_THRESHOLDS',
          message: 'ON and OFF thresholds must be whole integers.',
        };
      }
      parsedOn = onThreshold;
      parsedOff = offThreshold;
      if (parsedOff < 0 || parsedOn > 1023 || parsedOff >= parsedOn) {
        return {
          ok: false,
          status: 400,
          code: 'INVALID_THRESHOLDS',
          message: 'Invalid range: require 0 <= OFF < ON <= 1023.',
        };
      }
    }

    const existingId = this.commandIdByIdempotencyKey.get(idempotencyKey);
    if (existingId) {
      const existing = this.commandsById.get(existingId);
      if (existing) {
        return { ok: true, deduplicated: true, command: { ...existing } };
      }
    }

    if (this._isHeartbeatStale(now)) {
      this._markOffline('heartbeat_timeout');
    }

    if (!this.state.online) {
      return {
        ok: false,
        status: 503,
        code: 'DEVICE_OFFLINE',
        message: 'Controller is currently offline. Connect to its hotspot to update locally.',
      };
    }

    if (!this.state.bootId) {
      return {
        ok: false,
        status: 503,
        code: 'DEVICE_INITIALIZING',
        message: 'Controller has not completed session handshake yet.',
      };
    }

    const cmdId = `c_${crypto.randomBytes(12).toString('hex')}`;
    this.commandSeq += 1;

    const record = {
      cmdId,
      idempotencyKey,
      action: 'SET_LDR_THRESHOLDS',
      durationMs: isReset ? 0 : parsedOn,
      triggeredBy: username,
      status: 'publishing',
      createdAt: now,
      startedAt: null,
      ackAt: null,
      error: null,
    };

    const mqttCommand = isReset
      ? {
          cmdId,
          action: 'SET_LDR_THRESHOLDS',
          reset: true,
          ts: Math.floor(now / 1000),
          ttlSec: this.config.relay.commandTtlSec,
          bootId: this.state.bootId,
          sessionId: this.backendSessionId,
          seq: this.commandSeq,
        }
      : {
          cmdId,
          action: 'SET_LDR_THRESHOLDS',
          onThreshold: parsedOn,
          offThreshold: parsedOff,
          ts: Math.floor(now / 1000),
          ttlSec: this.config.relay.commandTtlSec,
          bootId: this.state.bootId,
          sessionId: this.backendSessionId,
          seq: this.commandSeq,
        };

    this.commandsById.set(cmdId, record);
    this.commandIdByIdempotencyKey.set(idempotencyKey, cmdId);
    this.commandHistory.unshift(record);
    if (this.commandHistory.length > MAX_COMMAND_HISTORY) {
      const removed = this.commandHistory.pop();
      if (removed && removed.cmdId !== this.state.activeCommandId) {
        this.commandsById.delete(removed.cmdId);
      }
    }
    if (this.commandIdByIdempotencyKey.size > MAX_IDEMPOTENCY_CACHE) {
      const oldestKey = this.commandIdByIdempotencyKey.keys().next().value;
      if (oldestKey) this.commandIdByIdempotencyKey.delete(oldestKey);
    }

    this._emitCommand(record);
    this._emitState();

    const ackTimer = setTimeout(() => {
      this._finalizeCommand(cmdId, 'timeout', 'Timed out waiting for Controller LDR ACK.');
      if (this._isHeartbeatStale()) {
        this._markOffline('heartbeat_timeout');
      } else {
        this._emitState();
      }
    }, this.config.relay.ackTimeoutMs);
    ackTimer.unref?.();
    this.ackTimers.set(cmdId, ackTimer);

    try {
      await publishCommand(mqttCommand);
      if (record.status === 'publishing') {
        record.status = 'awaiting_device';
        this._emitCommand(record);
        this._emitState();
      }
      return { ok: true, deduplicated: false, command: { ...record } };
    } catch (err) {
      this._finalizeCommand(cmdId, 'failed', err?.message || 'MQTT publish failed.');
      this._emitState();
      return {
        ok: false,
        status: 502,
        code: 'MQTT_PUBLISH_FAILED',
        message: 'Failed to deliver LDR threshold command to MQTT broker.',
      };
    }
  }

  shutdown() {
    if (this.heartbeatTimer) {
      clearInterval(this.heartbeatTimer);
      this.heartbeatTimer = null;
    }
    for (const timer of this.ackTimers.values()) {
      clearTimeout(timer);
    }
    this.ackTimers.clear();
  }
}
