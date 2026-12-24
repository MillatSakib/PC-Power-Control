import { WebSocketServer } from 'ws';
import {
  buildWsAad,
  decryptEnvelope,
  encryptEnvelope,
} from '../crypto/envelope.js';

export class RealtimeWsServer {
  constructor({ server, config, authService, deviceService, preferencesService, logger = console }) {
    this.config = config;
    this.authService = authService;
    this.deviceService = deviceService;
    this.preferencesService = preferencesService;
    this.logger = logger;
    /** @type {Set<import('ws').WebSocket & { sessionId?: string, username?: string, sessionKey?: Buffer, isAlive?: boolean }>} */
    this.clients = new Set();

    this.wss = new WebSocketServer({
      server,
      path: '/ws',
      maxPayload: 8 * 1024,
    });

    this.wss.on('connection', (ws) => this._handleConnection(ws));

    this._onStateChange = (state) => {
      this._broadcast({ type: 'device_state', state, ts: Date.now() });
    };
    this._onCommandUpdate = (command) => {
      this._broadcast({ type: 'command_update', command, ts: Date.now() });
    };
    this._onPreferencesChange = ({ username, preferences }) => {
      for (const ws of this.clients) {
        if (ws.username !== username || !ws.sessionId || !ws.sessionKey) continue;
        this._sendEncrypted(
          ws,
          { type: 'preferences_update', preferences, ts: Date.now() },
          ws.sessionKey,
          ws.sessionId,
          'msg'
        );
      }
    };
    this._onUpsAlert = (alert) => {
      for (const ws of this.clients) {
        if (!ws.sessionId || !ws.sessionKey) continue;
        const activeSession = this.authService.getSessionById(ws.sessionId);
        if (!activeSession) {
          ws.close(4401, 'Session expired');
          this.clients.delete(ws);
          continue;
        }
        const prefs = this.preferencesService ? this.preferencesService.get(ws.username) : null;
        const eventEnabled = (() => {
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
        })();
        const shouldSend = alert.simulated
          ? (!alert.username || ws.username === alert.username)
          : eventEnabled;
        if (!shouldSend) continue;
        this._sendEncrypted(
          ws,
          { type: 'ups_alert', alert, ts: Date.now() },
          ws.sessionKey,
          ws.sessionId,
          'msg'
        );
      }
    };

    this.deviceService.on('state_change', this._onStateChange);
    this.deviceService.on('command_update', this._onCommandUpdate);
    this.deviceService.on('ups_alert', this._onUpsAlert);
    this.preferencesService?.on('preferences_change', this._onPreferencesChange);

    this.pingTimer = setInterval(() => {
      for (const ws of this.clients) {
        if (!ws.isAlive) {
          ws.terminate();
          this.clients.delete(ws);
          continue;
        }
        ws.isAlive = false;
        ws.ping();
      }
    }, config.ws.pingIntervalMs);
    this.pingTimer.unref?.();
  }

  _sendEncrypted(ws, payload, key, keyId, channel = 'msg') {
    if (ws.readyState !== 1) return;
    const envelope = encryptEnvelope({
      payload,
      key,
      keyId,
      aad: buildWsAad('s2c', channel),
    });
    ws.send(JSON.stringify(envelope));
  }

  _broadcast(payload) {
    for (const ws of this.clients) {
      if (!ws.sessionId || !ws.sessionKey) continue;
      // Drop sockets whose session expired or was revoked.
      const activeSession = this.authService.getSessionById(ws.sessionId);
      if (!activeSession) {
        ws.close(4401, 'Session expired');
        this.clients.delete(ws);
        continue;
      }
      this._sendEncrypted(ws, payload, ws.sessionKey, ws.sessionId, 'msg');
    }
  }

  disconnectSession(sessionId) {
    for (const ws of this.clients) {
      if (ws.sessionId === sessionId) {
        ws.close(4401, 'Logged out');
        this.clients.delete(ws);
      }
    }
  }

  _handleConnection(ws) {
    ws.isAlive = true;
    ws.sessionId = undefined;
    ws.sessionKey = undefined;

    const authTimeout = setTimeout(() => {
      if (!ws.sessionId) {
        ws.close(4408, 'Authentication timeout');
      }
    }, this.config.ws.authTimeoutMs);
    authTimeout.unref?.();

    ws.on('pong', () => {
      ws.isAlive = true;
    });

    ws.on('message', (rawData) => {
      let envelope;
      try {
        envelope = JSON.parse(rawData.toString('utf8'));
      } catch {
        ws.close(4400, 'Encrypted JSON envelope required');
        return;
      }

      if (!ws.sessionId) {
        let authMsg;
        try {
          authMsg = decryptEnvelope({
            envelope,
            key: this.config.crypto.appKey,
            expectedKeyId: this.config.crypto.appKeyId,
            aad: buildWsAad('c2s', 'auth'),
          });
        } catch {
          ws.close(4401, 'Invalid encrypted auth frame');
          return;
        }

        const replayCheck = this.authService.checkFreshnessAndNonce(authMsg, 'ws-auth');
        if (!replayCheck.ok || authMsg.type !== 'auth') {
          this._sendEncrypted(
            ws,
            { type: 'auth_error', code: replayCheck.code || 'INVALID_AUTH', message: replayCheck.message || 'Auth required.' },
            this.config.crypto.appKey,
            this.config.crypto.appKeyId,
            'auth'
          );
          ws.close(4401, 'Authentication failed');
          return;
        }

        const tokenCheck = this.authService.verifyAccessToken(authMsg.token);
        if (!tokenCheck.ok) {
          this._sendEncrypted(
            ws,
            {
              type: 'auth_error',
              code: tokenCheck.code === 'TOKEN_EXPIRED' ? 'TOKEN_EXPIRED' : 'SESSION_EXPIRED',
              message: tokenCheck.message || 'Session is invalid or expired.',
            },
            this.config.crypto.appKey,
            this.config.crypto.appKeyId,
            'auth'
          );
          ws.close(4401, 'Invalid session');
          return;
        }
        const session = tokenCheck.session;

        clearTimeout(authTimeout);
        ws.sessionId = session.sessionId;
        ws.username = session.username;
        ws.sessionKey = session.sessionKey;
        this.clients.add(ws);

        this._sendEncrypted(
          ws,
          {
            type: 'auth_ok',
            serverTime: Date.now(),
            deviceId: this.config.deviceId,
            state: this.deviceService.getSnapshot(),
            commands: this.deviceService.getCommandHistory(),
            preferences: this.preferencesService ? this.preferencesService.get(session.username) : undefined,
          },
          ws.sessionKey,
          ws.sessionId,
          'msg'
        );
        return;
      }

      const activeSession = this.authService.getSessionById(ws.sessionId);
      if (!activeSession) {
        ws.close(4401, 'Session expired');
        this.clients.delete(ws);
        return;
      }

      let msg;
      try {
        msg = decryptEnvelope({
          envelope,
          key: ws.sessionKey,
          expectedKeyId: ws.sessionId,
          aad: buildWsAad('c2s', 'msg'),
        });
      } catch {
        this._sendEncrypted(
          ws,
          { type: 'error', code: 'DECRYPT_FAILED', message: 'Invalid encrypted frame.' },
          ws.sessionKey,
          ws.sessionId,
          'msg'
        );
        return;
      }

      const replayCheck = this.authService.checkFreshnessAndNonce(msg, `ws:${ws.sessionId}`);
      if (!replayCheck.ok) {
        this._sendEncrypted(
          ws,
          { type: 'error', code: replayCheck.code, message: replayCheck.message },
          ws.sessionKey,
          ws.sessionId,
          'msg'
        );
        return;
      }

      if (msg.type === 'ping') {
        this._sendEncrypted(ws, { type: 'pong', ts: Date.now() }, ws.sessionKey, ws.sessionId, 'msg');
      } else if (msg.type === 'request_state') {
        this._sendEncrypted(
          ws,
          {
            type: 'device_state',
            state: this.deviceService.getSnapshot(),
            commands: this.deviceService.getCommandHistory(),
            ts: Date.now(),
          },
          ws.sessionKey,
          ws.sessionId,
          'msg'
        );
      }
    });

    ws.on('close', () => {
      clearTimeout(authTimeout);
      this.clients.delete(ws);
    });

    ws.on('error', (err) => {
      this.logger.warn('[WS] Socket error:', err.message);
      clearTimeout(authTimeout);
      this.clients.delete(ws);
    });
  }

  stop() {
    clearInterval(this.pingTimer);
    this.deviceService.off('state_change', this._onStateChange);
    this.deviceService.off('command_update', this._onCommandUpdate);
    this.deviceService.off('ups_alert', this._onUpsAlert);
    this.preferencesService?.off('preferences_change', this._onPreferencesChange);
    for (const ws of this.clients) {
      ws.close(1001, 'Server shutting down');
    }
    this.clients.clear();
    return new Promise((resolve) => this.wss.close(() => resolve()));
  }
}
