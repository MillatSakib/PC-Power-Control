#pragma once

#include <Arduino.h>
#include <string.h>
#include "config.h"

/**
 * Guarantees exactly-once execution & anti-replay even if MQTT packets are
 * duplicated, replayed, or delayed across reconnects.
 */
class ReplayGuard {
 public:
  enum class CheckResult {
    OK,
    INVALID_FIELDS,
    WRONG_BOOT_ID,
    EXPIRED,
    DUPLICATE_CMD_ID,
    REPLAYED_SEQ
  };

  void reset() {
    cmdHead_ = 0;
    cmdCount_ = 0;
    sessionCount_ = 0;
    sessionHead_ = 0;
    memset(cmdIds_, 0, sizeof(cmdIds_));
    memset(sessions_, 0, sizeof(sessions_));
  }

  CheckResult validate(
      const char* cmdId,
      const char* bootId,
      const char* currentBootId,
      const char* sessionId,
      uint32_t seq,
      int64_t cmdTsSec,
      int64_t ttlSec,
      bool ntpSynced,
      int64_t nowSec) const {
    if (!cmdId || strlen(cmdId) < 8 || strlen(cmdId) >= CMD_ID_MAX_LEN) {
      return CheckResult::INVALID_FIELDS;
    }
    if (!bootId || !currentBootId || strlen(bootId) == 0) {
      return CheckResult::INVALID_FIELDS;
    }
    if (strcmp(bootId, currentBootId) != 0) {
      return CheckResult::WRONG_BOOT_ID;
    }
    if (!sessionId || strlen(sessionId) < 4 || strlen(sessionId) >= SESSION_ID_MAX_LEN || seq == 0) {
      return CheckResult::INVALID_FIELDS;
    }

    int64_t effectiveTtl = (ttlSec >= 5 && ttlSec <= 60) ? ttlSec : DEFAULT_CMD_TTL_SEC;
    if (ntpSynced) {
      if (cmdTsSec <= 0) return CheckResult::EXPIRED;
      int64_t ageSec = nowSec - cmdTsSec;
      if (ageSec > effectiveTtl || ageSec < -MAX_CLOCK_FUTURE_SKEW_SEC) {
        return CheckResult::EXPIRED;
      }
    }

    for (size_t i = 0; i < cmdCount_; ++i) {
      if (strcmp(cmdIds_[i], cmdId) == 0) {
        return CheckResult::DUPLICATE_CMD_ID;
      }
    }

    for (size_t i = 0; i < sessionCount_; ++i) {
      if (strcmp(sessions_[i].sessionId, sessionId) == 0) {
        if (seq <= sessions_[i].maxSeq) {
          return CheckResult::REPLAYED_SEQ;
        }
        break;
      }
    }

    return CheckResult::OK;
  }

  void record(const char* cmdId, const char* sessionId, uint32_t seq) {
    // Store cmdId in circular ring buffer.
    strncpy(cmdIds_[cmdHead_], cmdId, CMD_ID_MAX_LEN - 1);
    cmdIds_[cmdHead_][CMD_ID_MAX_LEN - 1] = '\0';
    cmdHead_ = (cmdHead_ + 1) % MAX_CMD_ID_HISTORY;
    if (cmdCount_ < MAX_CMD_ID_HISTORY) cmdCount_++;

    // Update monotonic maxSeq for sessionId.
    for (size_t i = 0; i < sessionCount_; ++i) {
      if (strcmp(sessions_[i].sessionId, sessionId) == 0) {
        if (seq > sessions_[i].maxSeq) sessions_[i].maxSeq = seq;
        return;
      }
    }

    strncpy(sessions_[sessionHead_].sessionId, sessionId, SESSION_ID_MAX_LEN - 1);
    sessions_[sessionHead_].sessionId[SESSION_ID_MAX_LEN - 1] = '\0';
    sessions_[sessionHead_].maxSeq = seq;
    sessionHead_ = (sessionHead_ + 1) % MAX_SESSION_HISTORY;
    if (sessionCount_ < MAX_SESSION_HISTORY) sessionCount_++;
  }

 private:
  static constexpr size_t CMD_ID_MAX_LEN = 36;
  static constexpr size_t SESSION_ID_MAX_LEN = 24;

  struct SessionTracker {
    char sessionId[SESSION_ID_MAX_LEN];
    uint32_t maxSeq;
  };

  char cmdIds_[MAX_CMD_ID_HISTORY][CMD_ID_MAX_LEN]{};
  size_t cmdHead_ = 0;
  size_t cmdCount_ = 0;

  SessionTracker sessions_[MAX_SESSION_HISTORY]{};
  size_t sessionHead_ = 0;
  size_t sessionCount_ = 0;
};
