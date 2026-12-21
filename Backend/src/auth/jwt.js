import crypto from 'node:crypto';
import { constantTimeEqualString } from '../crypto/envelope.js';

function base64UrlEncode(input) {
  return Buffer.from(input).toString('base64url');
}

function base64UrlDecodeJson(segment) {
  const raw = Buffer.from(segment, 'base64url').toString('utf8');
  return JSON.parse(raw);
}

/**
 * Signs an RFC 7519 HS256 JWT using Node.js built-in crypto (zero external deps).
 */
export function signJwt({ payload, secret, ttlMs, nowMs = Date.now() }) {
  const iat = Math.floor(nowMs / 1000);
  const exp = Math.floor((nowMs + ttlMs) / 1000);
  const header = { alg: 'HS256', typ: 'JWT' };
  const claims = { ...payload, iat, exp };

  const encodedHeader = base64UrlEncode(JSON.stringify(header));
  const encodedPayload = base64UrlEncode(JSON.stringify(claims));
  const signingInput = `${encodedHeader}.${encodedPayload}`;
  const signature = crypto
    .createHmac('sha256', secret)
    .update(signingInput)
    .digest('base64url');

  return {
    token: `${signingInput}.${signature}`,
    expiresAt: exp * 1000,
    iat: iat * 1000,
  };
}

/**
 * Verifies an HS256 JWT signature, algorithm header, expiry, and optional token type.
 */
export function verifyJwt({ token, secret, expectedType, nowMs = Date.now() }) {
  if (typeof token !== 'string') {
    return { ok: false, code: 'INVALID_TOKEN', message: 'JWT token must be a string.' };
  }
  const parts = token.split('.');
  if (parts.length !== 3) {
    return { ok: false, code: 'INVALID_TOKEN', message: 'Malformed JWT format.' };
  }

  const [encodedHeader, encodedPayload, providedSig] = parts;
  const signingInput = `${encodedHeader}.${encodedPayload}`;
  const expectedSig = crypto
    .createHmac('sha256', secret)
    .update(signingInput)
    .digest('base64url');

  if (!constantTimeEqualString(providedSig, expectedSig)) {
    return { ok: false, code: 'INVALID_SIGNATURE', message: 'JWT signature verification failed.' };
  }

  let header;
  let claims;
  try {
    header = base64UrlDecodeJson(encodedHeader);
    claims = base64UrlDecodeJson(encodedPayload);
  } catch {
    return { ok: false, code: 'INVALID_TOKEN', message: 'JWT JSON decoding failed.' };
  }

  if (header?.alg !== 'HS256' || header?.typ !== 'JWT') {
    return { ok: false, code: 'INVALID_ALGORITHM', message: 'Unsupported JWT algorithm or type.' };
  }

  if (expectedType && claims?.typ !== expectedType) {
    return { ok: false, code: 'WRONG_TOKEN_TYPE', message: `Expected ${expectedType} JWT.` };
  }

  const nowSec = Math.floor(nowMs / 1000);
  if (!Number.isFinite(claims?.exp) || claims.exp <= nowSec) {
    return { ok: false, code: 'TOKEN_EXPIRED', message: 'JWT token has expired.' };
  }

  return { ok: true, claims };
}
