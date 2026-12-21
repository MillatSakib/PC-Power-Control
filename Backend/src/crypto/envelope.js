import crypto from 'node:crypto';

export const ENVELOPE_VERSION = 1;
export const IV_LENGTH_BYTES = 12;
export const TAG_LENGTH_BYTES = 16;
export const KEY_LENGTH_BYTES = 32;
export const ENCRYPTION_HEADER = 'aes-256-gcm-v1';

const BASE64_REGEX = /^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/;

function assertKey(keyBuffer) {
  if (!Buffer.isBuffer(keyBuffer) || keyBuffer.length !== KEY_LENGTH_BYTES) {
    throw new TypeError(`AES-256-GCM key must be a ${KEY_LENGTH_BYTES}-byte Buffer.`);
  }
}

function decodeStrictBase64(value, fieldName) {
  if (typeof value !== 'string' || !BASE64_REGEX.test(value)) {
    throw new Error(`Invalid base64 encoding in envelope field "${fieldName}".`);
  }
  return Buffer.from(value, 'base64');
}

export function validateEnvelopeShape(envelope) {
  if (!envelope || typeof envelope !== 'object' || Array.isArray(envelope)) {
    throw new Error('Envelope must be a JSON object.');
  }
  const keys = Object.keys(envelope);
  if (keys.length > 5) {
    throw new Error('Envelope contains unexpected fields.');
  }
  if (envelope.v !== ENVELOPE_VERSION) {
    throw new Error(`Unsupported envelope version: ${String(envelope.v)}.`);
  }
  if (typeof envelope.kid !== 'string' || envelope.kid.length < 1 || envelope.kid.length > 64) {
    throw new Error('Envelope kid must be a non-empty string up to 64 chars.');
  }
  if (typeof envelope.iv !== 'string' || typeof envelope.ct !== 'string' || typeof envelope.tag !== 'string') {
    throw new Error('Envelope iv, ct, and tag must be base64 strings.');
  }
  return envelope;
}

/**
 * Encrypts a JSON-serializable payload with AES-256-GCM and binds it to AAD.
 * Wire format is identical across Node.js, NodeMCU (BearSSL), and Android (javax.crypto).
 */
export function encryptEnvelope({ payload, key, keyId, aad }) {
  assertKey(key);
  if (typeof keyId !== 'string' || !keyId) {
    throw new TypeError('keyId must be a non-empty string.');
  }
  if (typeof aad !== 'string' || !aad) {
    throw new TypeError('aad must be a non-empty string.');
  }

  const plaintext = Buffer.from(JSON.stringify(payload), 'utf8');
  const iv = crypto.randomBytes(IV_LENGTH_BYTES);
  const cipher = crypto.createCipheriv('aes-256-gcm', key, iv, {
    authTagLength: TAG_LENGTH_BYTES,
  });
  cipher.setAAD(Buffer.from(aad, 'utf8'));

  const ciphertext = Buffer.concat([cipher.update(plaintext), cipher.final()]);
  const tag = cipher.getAuthTag();

  return {
    v: ENVELOPE_VERSION,
    kid: keyId,
    iv: iv.toString('base64'),
    ct: ciphertext.toString('base64'),
    tag: tag.toString('base64'),
  };
}

/**
 * Decrypts and authenticates an AES-256-GCM envelope bound to the expected AAD.
 */
export function decryptEnvelope({ envelope, key, expectedKeyId, aad }) {
  assertKey(key);
  validateEnvelopeShape(envelope);

  if (expectedKeyId && envelope.kid !== expectedKeyId) {
    throw new Error(`Envelope key ID mismatch: expected "${expectedKeyId}".`);
  }
  if (typeof aad !== 'string' || !aad) {
    throw new TypeError('aad must be a non-empty string.');
  }

  const iv = decodeStrictBase64(envelope.iv, 'iv');
  const ct = decodeStrictBase64(envelope.ct, 'ct');
  const tag = decodeStrictBase64(envelope.tag, 'tag');

  if (iv.length !== IV_LENGTH_BYTES) {
    throw new Error(`Invalid IV length: expected ${IV_LENGTH_BYTES} bytes.`);
  }
  if (tag.length !== TAG_LENGTH_BYTES) {
    throw new Error(`Invalid auth tag length: expected ${TAG_LENGTH_BYTES} bytes.`);
  }

  const decipher = crypto.createDecipheriv('aes-256-gcm', key, iv, {
    authTagLength: TAG_LENGTH_BYTES,
  });
  decipher.setAAD(Buffer.from(aad, 'utf8'));
  decipher.setAuthTag(tag);

  const plaintext = Buffer.concat([decipher.update(ct), decipher.final()]);
  const parsed = JSON.parse(plaintext.toString('utf8'));
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    throw new Error('Decrypted payload must be a JSON object.');
  }
  return parsed;
}

export function buildMqttAad(direction, topic) {
  return `mqtt|${direction}|${topic}`;
}

export function buildApiAad(direction, method, path) {
  return `api|${direction}|${method.toUpperCase()}|${path}`;
}

export function buildWsAad(direction, channel) {
  return `ws|${direction}|${channel}`;
}

export function constantTimeEqualString(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string') return false;
  const bufA = Buffer.from(a, 'utf8');
  const bufB = Buffer.from(b, 'utf8');
  if (bufA.length !== bufB.length) return false;
  return crypto.timingSafeEqual(bufA, bufB);
}
