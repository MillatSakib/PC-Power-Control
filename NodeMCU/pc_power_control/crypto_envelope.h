#pragma once

#include <Arduino.h>
#include <ArduinoJson.h>
#include <bearssl/bearssl.h>
#include <string.h>

namespace CryptoEnvelope {

constexpr uint8_t ENVELOPE_VERSION = 1;
constexpr size_t KEY_LEN = 32;
constexpr size_t IV_LEN = 12;
constexpr size_t TAG_LEN = 16;

inline int hexNibble(char c) {
  if (c >= '0' && c <= '9') return c - '0';
  if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
  if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
  return -1;
}

inline bool hexToBytes(const char* hex, uint8_t* out, size_t expectedLen) {
  if (!hex || strlen(hex) != expectedLen * 2) return false;
  for (size_t i = 0; i < expectedLen; ++i) {
    int hi = hexNibble(hex[i * 2]);
    int lo = hexNibble(hex[i * 2 + 1]);
    if (hi < 0 || lo < 0) return false;
    out[i] = static_cast<uint8_t>((hi << 4) | lo);
  }
  return true;
}

inline void bytesToHex(const uint8_t* in, size_t len, char* out) {
  static const char HEX_DIGITS[] = "0123456789abcdef";
  for (size_t i = 0; i < len; ++i) {
    out[i * 2] = HEX_DIGITS[(in[i] >> 4) & 0x0F];
    out[i * 2 + 1] = HEX_DIGITS[in[i] & 0x0F];
  }
  out[len * 2] = '\0';
}

inline int b64Value(char c) {
  if (c >= 'A' && c <= 'Z') return c - 'A';
  if (c >= 'a' && c <= 'z') return 26 + (c - 'a');
  if (c >= '0' && c <= '9') return 52 + (c - '0');
  if (c == '+') return 62;
  if (c == '/') return 63;
  return -1;
}

inline size_t base64EncodedLength(size_t inputLen) {
  return ((inputLen + 2) / 3) * 4;
}

inline bool base64Encode(const uint8_t* input, size_t inputLen, char* out, size_t outSize) {
  static const char B64_TABLE[] =
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
  size_t needed = base64EncodedLength(inputLen);
  if (!out || outSize < needed + 1) return false;

  size_t j = 0;
  for (size_t i = 0; i < inputLen; i += 3) {
    uint32_t octetA = input[i];
    uint32_t octetB = (i + 1 < inputLen) ? input[i + 1] : 0;
    uint32_t octetC = (i + 2 < inputLen) ? input[i + 2] : 0;
    uint32_t triple = (octetA << 16) | (octetB << 8) | octetC;

    out[j++] = B64_TABLE[(triple >> 18) & 0x3F];
    out[j++] = B64_TABLE[(triple >> 12) & 0x3F];
    out[j++] = (i + 1 < inputLen) ? B64_TABLE[(triple >> 6) & 0x3F] : '=';
    out[j++] = (i + 2 < inputLen) ? B64_TABLE[triple & 0x3F] : '=';
  }
  out[j] = '\0';
  return true;
}

inline bool base64Decode(const char* input, uint8_t* out, size_t outCap, size_t* outLen) {
  if (!input || !out || !outLen) return false;
  size_t len = strlen(input);
  if (len == 0) {
    *outLen = 0;
    return true;
  }
  if ((len % 4) != 0) return false;

  size_t padding = 0;
  if (input[len - 1] == '=') padding++;
  if (len >= 2 && input[len - 2] == '=') padding++;

  size_t decodedLen = (len / 4) * 3 - padding;
  if (decodedLen > outCap) return false;

  size_t j = 0;
  for (size_t i = 0; i < len; i += 4) {
    int a = b64Value(input[i]);
    int b = b64Value(input[i + 1]);
    if (a < 0 || b < 0) return false;

    bool padC = (input[i + 2] == '=');
    bool padD = (input[i + 3] == '=');
    if ((padC || padD) && (i + 4 < len)) return false;
    if (padC && !padD) return false;

    int c = padC ? 0 : b64Value(input[i + 2]);
    int d = padD ? 0 : b64Value(input[i + 3]);
    if (c < 0 || d < 0) return false;

    uint32_t triple = (static_cast<uint32_t>(a) << 18) |
                      (static_cast<uint32_t>(b) << 12) |
                      (static_cast<uint32_t>(c) << 6) |
                      static_cast<uint32_t>(d);

    out[j++] = static_cast<uint8_t>((triple >> 16) & 0xFF);
    if (!padC) out[j++] = static_cast<uint8_t>((triple >> 8) & 0xFF);
    if (!padD) out[j++] = static_cast<uint8_t>(triple & 0xFF);
  }
  *outLen = j;
  return true;
}

inline void buildMqttAad(const char* direction, const char* topic, char* out, size_t outSize) {
  snprintf(out, outSize, "mqtt|%s|%s", direction, topic);
}

inline void secureZero(void* ptr, size_t len) {
  volatile uint8_t* p = static_cast<volatile uint8_t*>(ptr);
  while (len--) *p++ = 0;
}

class AesGcmCodec {
 public:
  bool init(const char* keyHex, const char* keyId) {
    if (!keyId || strlen(keyId) == 0 || strlen(keyId) >= sizeof(keyId_)) return false;
    if (!hexToBytes(keyHex, key_, KEY_LEN)) return false;
    strncpy(keyId_, keyId, sizeof(keyId_) - 1);
    keyId_[sizeof(keyId_) - 1] = '\0';

    // Initialize boot-unique salt for mathematically collision-free 12-byte GCM IVs.
    uint32_t r = ESP.random();
    memcpy(bootSalt_, &r, 4);
    ivCounter_ = 0;
    initialized_ = true;
    return true;
  }

  bool isReady() const { return initialized_; }

  void nextIv(uint8_t iv[IV_LEN]) {
    ivCounter_++;
    memcpy(iv, bootSalt_, 4);
    iv[4] = static_cast<uint8_t>((ivCounter_ >> 24) & 0xFF);
    iv[5] = static_cast<uint8_t>((ivCounter_ >> 16) & 0xFF);
    iv[6] = static_cast<uint8_t>((ivCounter_ >> 8) & 0xFF);
    iv[7] = static_cast<uint8_t>(ivCounter_ & 0xFF);
    uint32_t r = ESP.random();
    memcpy(iv + 8, &r, 4);
  }

  /**
   * Encrypts UTF-8 JSON plaintext into wire envelope:
   * {"v":1,"kid":"...","iv":"...","ct":"...","tag":"..."}
   */
  bool encryptToEnvelope(
      const char* plaintextJson,
      const char* aad,
      char* outEnvelope,
      size_t outEnvelopeSize) {
    if (!initialized_ || !plaintextJson || !aad || !outEnvelope) return false;

    size_t ptLen = strlen(plaintextJson);
    if (ptLen > sizeof(workBuf_)) return false;

    memcpy(workBuf_, plaintextJson, ptLen);

    nextIv(ivBuf_);

    br_aes_big_ctr_init(&aesCtx_, key_, KEY_LEN);
    br_gcm_init(&gcmCtx_, &aesCtx_.vtable, br_ghash_ctmul32);
    br_gcm_reset(&gcmCtx_, ivBuf_, IV_LEN);
    br_gcm_aad_inject(&gcmCtx_, aad, strlen(aad));
    br_gcm_flip(&gcmCtx_);
    br_gcm_run(&gcmCtx_, 1, workBuf_, ptLen);
    br_gcm_get_tag(&gcmCtx_, tagBuf_);

    if (!base64Encode(ivBuf_, IV_LEN, ivB64_, sizeof(ivB64_)) ||
        !base64Encode(tagBuf_, TAG_LEN, tagB64_, sizeof(tagB64_)) ||
        !base64Encode(workBuf_, ptLen, ctB64_, sizeof(ctB64_))) {
      secureZero(workBuf_, ptLen);
      secureZero(tagBuf_, sizeof(tagBuf_));
      return false;
    }

    int written = snprintf(
        outEnvelope,
        outEnvelopeSize,
        "{\"v\":%u,\"kid\":\"%s\",\"iv\":\"%s\",\"ct\":\"%s\",\"tag\":\"%s\"}",
        ENVELOPE_VERSION,
        keyId_,
        ivB64_,
        ctB64_,
        tagB64_);

    secureZero(workBuf_, ptLen);
    secureZero(tagBuf_, sizeof(tagBuf_));
    return written > 0 && static_cast<size_t>(written) < outEnvelopeSize;
  }

  /**
   * Decrypts and authenticates an incoming AES-256-GCM wire envelope.
   * Zeroes out plaintext buffer immediately if tag verification fails.
   */
  bool decryptEnvelope(
      const char* envelopeJson,
      size_t envelopeLen,
      const char* aad,
      char* outPlaintext,
      size_t outPlaintextCap) {
    if (!initialized_ || !envelopeJson || !aad || !outPlaintext || outPlaintextCap < 2) {
      return false;
    }

    JsonDocument doc;
    DeserializationError err = deserializeJson(doc, envelopeJson, envelopeLen);
    if (err || !doc.is<JsonObject>()) return false;

    int version = doc["v"] | 0;
    if (version != ENVELOPE_VERSION) return false;
    const char* kid = doc["kid"];
    const char* ivB64 = doc["iv"];
    const char* ctB64 = doc["ct"];
    const char* tagB64 = doc["tag"];
    if (!kid || !ivB64 || !ctB64 || !tagB64) return false;
    if (strcmp(kid, keyId_) != 0) return false;

    size_t ivLen = 0;
    size_t tagLen = 0;
    size_t ctLen = 0;

    if (!base64Decode(ivB64, ivBuf_, sizeof(ivBuf_), &ivLen) || ivLen != IV_LEN) return false;
    if (!base64Decode(tagB64, tagBuf_, sizeof(tagBuf_), &tagLen) || tagLen != TAG_LEN) return false;
    if (!base64Decode(ctB64, reinterpret_cast<uint8_t*>(outPlaintext), outPlaintextCap - 1, &ctLen)) {
      secureZero(outPlaintext, outPlaintextCap);
      return false;
    }

    br_aes_big_ctr_init(&aesCtx_, key_, KEY_LEN);
    br_gcm_init(&gcmCtx_, &aesCtx_.vtable, br_ghash_ctmul32);
    br_gcm_reset(&gcmCtx_, ivBuf_, IV_LEN);
    br_gcm_aad_inject(&gcmCtx_, aad, strlen(aad));
    br_gcm_flip(&gcmCtx_);
    br_gcm_run(&gcmCtx_, 0, outPlaintext, ctLen);

    int tagOk = br_gcm_check_tag(&gcmCtx_, tagBuf_);
    secureZero(tagBuf_, sizeof(tagBuf_));
    if (tagOk != 1) {
      secureZero(outPlaintext, outPlaintextCap);
      return false;
    }

    outPlaintext[ctLen] = '\0';
    return true;
  }

 private:
  uint8_t key_[KEY_LEN]{};
  char keyId_[32]{};
  uint8_t bootSalt_[4]{};
  uint32_t ivCounter_ = 0;
  bool initialized_ = false;

  // Kept off the ESP8266 stack (4 KB cont stack) and sized cleanly for MQTTS heap headroom.
  uint8_t workBuf_[320]{};
  uint8_t ivBuf_[IV_LEN]{};
  uint8_t tagBuf_[TAG_LEN]{};
  char ivB64_[24]{};
  char tagB64_[32]{};
  char ctB64_[440]{};
  br_aes_big_ctr_keys aesCtx_{};
  br_gcm_context gcmCtx_{};
};

}  // namespace CryptoEnvelope
