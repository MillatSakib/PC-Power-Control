import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { constantTimeEqualString } from '../crypto/envelope.js';
import { signJwt, verifyJwt } from './jwt.js';

function sha256Hex(value) {
  return crypto.createHash('sha256').update(value).digest('hex');
}

const REFRESH_GRACE_MS = 60_000;
const ACTIVITY_PERSIST_INTERVAL_MS = 60_000;

export class AuthService {
  constructor(config) {
    this.config = config;
    /**
     * @type {Map<string, {
     *   sessionId: string,
     *   username: string,
     *   sessionKey: Buffer,
     *   sessionKeyHex: string,
     *   refreshTokenHash: string,
     *   prevRefreshTokenHash: string | null,
     *   prevRefreshValidUntil: number,
     *   createdAt: number,
     *   lastActiveAt: number,
     *   expiresAt: number
     * }>}
     */
    this.sessionsById = new Map();
    /** @type {Map<string, { count: number, windowStart: number, lockedUntil: number }>} */
    this.loginAttemptsByIp = new Map();
    /** @type {Map<string, number>} */
    this.seenNonces = new Map();
    this.lastPruneAt = Date.now();
    this.lastActivityPersistAt = 0;

    this._loadSessions();
  }

  _loadSessions() {
    const storePath = this.config.auth.sessionStorePath;
    if (!storePath || !fs.existsSync(storePath)) return;

    try {
      const raw = fs.readFileSync(storePath, 'utf8');
      const parsed = JSON.parse(raw);
      if (!Array.isArray(parsed)) return;

      const now = Date.now();
      for (const entry of parsed) {
        if (!entry?.sessionId || !entry?.sessionKeyHex || !entry?.refreshTokenHash) continue;
        if (!/^[0-9a-f]{64}$/i.test(entry.sessionKeyHex)) continue;
        if (!Number.isFinite(entry.expiresAt) || entry.expiresAt <= now) continue;

        this.sessionsById.set(entry.sessionId, {
          sessionId: entry.sessionId,
          username: String(entry.username || this.config.adminUsername),
          sessionKey: Buffer.from(entry.sessionKeyHex, 'hex'),
          sessionKeyHex: entry.sessionKeyHex.toLowerCase(),
          refreshTokenHash: entry.refreshTokenHash,
          prevRefreshTokenHash: entry.prevRefreshTokenHash || null,
          prevRefreshValidUntil: Number(entry.prevRefreshValidUntil || 0),
          createdAt: Number(entry.createdAt || now),
          lastActiveAt: Number(entry.lastActiveAt || now),
          expiresAt: Number(entry.expiresAt),
        });
      }
    } catch (err) {
      console.warn('[AUTH] Could not load persisted sessions:', err.message);
    }
  }

  _persistSessions() {
    const storePath = this.config.auth.sessionStorePath;
    if (!storePath) return;

    try {
      const dir = path.dirname(storePath);
      fs.mkdirSync(dir, { recursive: true });

      const serializable = Array.from(this.sessionsById.values()).map((s) => ({
        sessionId: s.sessionId,
        username: s.username,
        sessionKeyHex: s.sessionKeyHex,
        refreshTokenHash: s.refreshTokenHash,
        prevRefreshTokenHash: s.prevRefreshTokenHash,
        prevRefreshValidUntil: s.prevRefreshValidUntil,
        createdAt: s.createdAt,
        lastActiveAt: s.lastActiveAt,
        expiresAt: s.expiresAt,
      }));

      const tmpPath = `${storePath}.${process.pid}.tmp`;
      fs.writeFileSync(tmpPath, JSON.stringify(serializable, null, 2), { mode: 0o600 });
      fs.renameSync(tmpPath, storePath);
    } catch (err) {
      console.warn('[AUTH] Could not persist sessions:', err.message);
    }
  }

  _prune(now = Date.now()) {
    if (now - this.lastPruneAt < 30_000) return;
    this.lastPruneAt = now;

    let removed = false;
    for (const [sessionId, session] of this.sessionsById.entries()) {
      const inactivityExpired = now - session.lastActiveAt > this.config.auth.sessionTtlMs;
      if (session.expiresAt <= now || inactivityExpired) {
        this.sessionsById.delete(sessionId);
        removed = true;
      }
    }
    if (removed) {
      this._persistSessions();
    }

    for (const [nonce, expiresAt] of this.seenNonces.entries()) {
      if (expiresAt <= now) this.seenNonces.delete(nonce);
    }

    for (const [ip, rec] of this.loginAttemptsByIp.entries()) {
      const windowExpired = now - rec.windowStart > this.config.auth.loginWindowMs;
      if (windowExpired && rec.lockedUntil <= now) {
        this.loginAttemptsByIp.delete(ip);
      }
    }
  }

  _issueTokenPair(session, now = Date.now()) {
    const access = signJwt({
      payload: {
        sub: session.username,
        sid: session.sessionId,
        typ: 'access',
        jti: crypto.randomBytes(12).toString('hex'),
      },
      secret: this.config.auth.jwtSecret,
      ttlMs: this.config.auth.jwtAccessTtlMs,
      nowMs: now,
    });

    const refresh = signJwt({
      payload: {
        sub: session.username,
        sid: session.sessionId,
        typ: 'refresh',
        jti: crypto.randomBytes(12).toString('hex'),
      },
      secret: this.config.auth.jwtSecret,
      ttlMs: this.config.auth.sessionTtlMs,
      nowMs: now,
    });

    return { access, refresh };
  }

  _formatSessionResponse(session, access, refresh) {
    return {
      token: access.token,
      refreshToken: refresh.token,
      sessionId: session.sessionId,
      sessionKeyHex: session.sessionKeyHex,
      username: session.username,
      expiresAt: access.expiresAt,
      refreshExpiresAt: refresh.expiresAt,
      inactivityTtlMs: this.config.auth.sessionTtlMs,
    };
  }

  checkFreshnessAndNonce(payload, scope = 'api', now = Date.now()) {
    this._prune(now);

    const ts = Number(payload?.ts);
    const nonce = payload?.nonce;
    if (!Number.isFinite(ts)) {
      return { ok: false, code: 'MISSING_TIMESTAMP', message: 'Request payload requires a numeric timestamp (ts).' };
    }
    if (typeof nonce !== 'string' || nonce.length < 12 || nonce.length > 96) {
      return { ok: false, code: 'INVALID_NONCE', message: 'Request payload requires a unique nonce (12-96 chars).' };
    }

    const maxSkew = this.config.auth.apiMaxClockSkewMs;
    if (Math.abs(now - ts) > maxSkew) {
      return { ok: false, code: 'STALE_REQUEST', message: 'Request timestamp is outside the allowed clock window.' };
    }

    const cacheKey = `${scope}:${nonce}`;
    if (this.seenNonces.has(cacheKey)) {
      return { ok: false, code: 'REPLAY_DETECTED', message: 'Duplicate request nonce rejected.' };
    }

    this.seenNonces.set(cacheKey, now + maxSkew * 2);
    if (this.seenNonces.size > 20_000) {
      const firstKey = this.seenNonces.keys().next().value;
      if (firstKey) this.seenNonces.delete(firstKey);
    }

    return { ok: true };
  }

  login({ username, password, ip }) {
    const now = Date.now();
    this._prune(now);

    const ipKey = ip || 'unknown';
    const record = this.loginAttemptsByIp.get(ipKey);
    if (record && record.lockedUntil > now) {
      const retryAfterSec = Math.ceil((record.lockedUntil - now) / 1000);
      return {
        ok: false,
        status: 429,
        code: 'RATE_LIMITED',
        message: `Too many failed login attempts. Try again in ${retryAfterSec}s.`,
        retryAfterSec,
      };
    }

    const validUsername = constantTimeEqualString(
      typeof username === 'string' ? username.trim() : '',
      this.config.adminUsername
    );

    const candidateHash =
      typeof password === 'string'
        ? crypto.scryptSync(password, this.config.adminPasswordHash.salt, 64).toString('hex')
        : '';
    const validPassword = constantTimeEqualString(
      candidateHash,
      this.config.adminPasswordHash.hash
    );

    if (!validUsername || !validPassword) {
      const current =
        record && now - record.windowStart <= this.config.auth.loginWindowMs
          ? record
          : { count: 0, windowStart: now, lockedUntil: 0 };
      current.count += 1;
      if (current.count >= this.config.auth.loginMaxAttempts) {
        current.lockedUntil = now + this.config.auth.loginLockoutMs;
      }
      this.loginAttemptsByIp.set(ipKey, current);

      return {
        ok: false,
        status: 401,
        code: 'INVALID_CREDENTIALS',
        message: 'Invalid username or password.',
      };
    }

    this.loginAttemptsByIp.delete(ipKey);

    const sessionId = `s_${crypto.randomBytes(12).toString('hex')}`;
    const sessionKey = crypto.randomBytes(32);
    const session = {
      sessionId,
      username: this.config.adminUsername,
      sessionKey,
      sessionKeyHex: sessionKey.toString('hex'),
      refreshTokenHash: '',
      prevRefreshTokenHash: null,
      prevRefreshValidUntil: 0,
      createdAt: now,
      lastActiveAt: now,
      expiresAt: now + this.config.auth.sessionTtlMs,
    };

    const { access, refresh } = this._issueTokenPair(session, now);
    session.refreshTokenHash = sha256Hex(refresh.token);
    session.expiresAt = refresh.expiresAt;

    this.sessionsById.set(sessionId, session);
    this._persistSessions();

    return {
      ok: true,
      session: this._formatSessionResponse(session, access, refresh),
    };
  }

  /**
   * Sliding 30-day refresh: rotates BOTH access and refresh JWTs and extends inactivity expiry.
   */
  refreshSession(refreshToken) {
    const now = Date.now();
    this._prune(now);

    const verified = verifyJwt({
      token: refreshToken,
      secret: this.config.auth.jwtSecret,
      expectedType: 'refresh',
      nowMs: now,
    });

    if (!verified.ok) {
      return {
        ok: false,
        status: 401,
        code: verified.code === 'TOKEN_EXPIRED' ? 'SESSION_EXPIRED' : 'INVALID_REFRESH_TOKEN',
        message: 'Session expired. Please sign in again.',
      };
    }

    const sessionId = verified.claims.sid;
    const session = this.sessionsById.get(sessionId);
    if (!session) {
      return {
        ok: false,
        status: 401,
        code: 'SESSION_EXPIRED',
        message: 'Session is no longer active. Please sign in again.',
      };
    }

    const inactivityExpired = now - session.lastActiveAt > this.config.auth.sessionTtlMs;
    if (session.expiresAt <= now || inactivityExpired) {
      this.sessionsById.delete(sessionId);
      this._persistSessions();
      return {
        ok: false,
        status: 401,
        code: 'SESSION_EXPIRED',
        message: 'Session expired due to 30 days of inactivity. Please sign in again.',
      };
    }

    const presentedHash = sha256Hex(refreshToken);
    const matchesCurrent = constantTimeEqualString(presentedHash, session.refreshTokenHash);
    const matchesGrace =
      session.prevRefreshTokenHash &&
      session.prevRefreshValidUntil > now &&
      constantTimeEqualString(presentedHash, session.prevRefreshTokenHash);

    if (!matchesCurrent && !matchesGrace) {
      // Possible token reuse outside grace window -> revoke session defensively.
      this.sessionsById.delete(sessionId);
      this._persistSessions();
      return {
        ok: false,
        status: 401,
        code: 'INVALID_REFRESH_TOKEN',
        message: 'Refresh token is no longer valid. Please sign in again.',
      };
    }

    const { access, refresh } = this._issueTokenPair(session, now);
    session.prevRefreshTokenHash = session.refreshTokenHash;
    session.prevRefreshValidUntil = now + REFRESH_GRACE_MS;
    session.refreshTokenHash = sha256Hex(refresh.token);
    session.lastActiveAt = now;
    session.expiresAt = refresh.expiresAt;
    this._persistSessions();

    return {
      ok: true,
      session: this._formatSessionResponse(session, access, refresh),
    };
  }

  _touchActivity(session, now) {
    session.lastActiveAt = now;
    if (now - this.lastActivityPersistAt >= ACTIVITY_PERSIST_INTERVAL_MS) {
      this.lastActivityPersistAt = now;
      this._persistSessions();
    }
  }

  verifyAccessToken(token) {
    const now = Date.now();
    this._prune(now);

    const verified = verifyJwt({
      token,
      secret: this.config.auth.jwtSecret,
      expectedType: 'access',
      nowMs: now,
    });

    if (!verified.ok) {
      return { ok: false, code: verified.code, message: verified.message };
    }

    const session = this.sessionsById.get(verified.claims.sid);
    if (!session) {
      return { ok: false, code: 'SESSION_EXPIRED', message: 'Session is invalid or revoked.' };
    }

    const inactivityExpired = now - session.lastActiveAt > this.config.auth.sessionTtlMs;
    if (session.expiresAt <= now || inactivityExpired) {
      this.sessionsById.delete(session.sessionId);
      this._persistSessions();
      return { ok: false, code: 'SESSION_EXPIRED', message: 'Session expired due to inactivity.' };
    }

    this._touchActivity(session, now);
    return { ok: true, session };
  }

  getSessionByToken(token) {
    const result = this.verifyAccessToken(token);
    return result.ok ? result.session : null;
  }

  getSessionById(sessionId) {
    if (typeof sessionId !== 'string' || !sessionId) return null;
    const now = Date.now();
    const session = this.sessionsById.get(sessionId);
    if (!session) return null;
    const inactivityExpired = now - session.lastActiveAt > this.config.auth.sessionTtlMs;
    if (session.expiresAt <= now || inactivityExpired) {
      this.sessionsById.delete(sessionId);
      this._persistSessions();
      return null;
    }
    return session;
  }

  revokeBySessionId(sessionId) {
    const deleted = this.sessionsById.delete(sessionId);
    if (deleted) {
      this._persistSessions();
    }
    return deleted;
  }
}
