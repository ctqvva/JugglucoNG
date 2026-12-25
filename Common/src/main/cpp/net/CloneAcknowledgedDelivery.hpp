#pragma once

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <ctime>
#include <mutex>
#include <string>
#include <string_view>
#include <vector>

// Android's ordinary steady_clock omits deep sleep. Refresh time is elapsed
// session time, even when the device is mostly sleeping between syncs.
struct CloneElapsedClock {
  using time_point = std::chrono::steady_clock::time_point;
  static time_point now() {
#ifdef __ANDROID__
    timespec elapsed{};
    if (::clock_gettime(CLOCK_BOOTTIME, &elapsed) == 0) {
      using namespace std::chrono;
      return time_point(duration_cast<time_point::duration>(
          seconds(elapsed.tv_sec) + nanoseconds(elapsed.tv_nsec)));
    }
#endif
    return std::chrono::steady_clock::now();
  }
};

// Exact-payload, bounded sender cache for acknowledged writes within one
// logical Clone session. The caller owns the send and its acknowledgement.
template <std::size_t MaxEntries, std::size_t MaxBytes, int RefreshSeconds = 0,
          typename Clock = CloneElapsedClock>
class CloneAcknowledgedDelivery {
  static_assert(MaxEntries > 0);
  using TimePoint = typename Clock::time_point;
  struct Entry {
    std::string path;
    std::string companionPath;
    std::string bytes;
    TimePoint sentAt;
  };

  static bool fresh(TimePoint sentAt) {
    if constexpr (RefreshSeconds > 0) {
      const auto elapsed = Clock::now() - sentAt;
      return elapsed >= TimePoint::duration::zero() &&
          elapsed < std::chrono::seconds(RefreshSeconds);
    }
    return true;
  }

  std::mutex mutex;
  std::vector<Entry> sent;
  uint64_t generation = 0;
  uint64_t resetEpoch = 0;

public:
  void reset() {
    std::lock_guard lock(mutex);
    ++resetEpoch;
    sent.clear();
  }

  // 0 = send failed, 1 = sent, 2 = already delivered.
  template <typename CurrentGeneration, typename Send>
  int deliver(uint64_t current, std::string_view path,
              std::string_view companionPath, std::string_view bytes,
               CurrentGeneration currentGeneration, Send send) {
    uint64_t epoch;
    {
      std::lock_guard lock(mutex);
      if (current != generation) {
        generation = current;
        sent.clear();
      }
      epoch = resetEpoch;
      const auto entry = std::find_if(sent.begin(), sent.end(),
          [&](const Entry &item) { return item.path == path; });
      if (entry != sent.end()) {
        if (entry->companionPath == companionPath && entry->bytes == bytes &&
            fresh(entry->sentAt))
          return 2;  // already delivered
        // A changed pair can partially overwrite the old one before failing.
        // Never allow the old entry to suppress a retry after that point.
        sent.erase(entry);
      }
    }

    if (!send())
      return 0;

    std::lock_guard lock(mutex);
    if (current != 0 && current == generation && current == currentGeneration() &&
        epoch == resetEpoch && bytes.size() <= MaxBytes) {
      if (sent.size() == MaxEntries)
        sent.erase(sent.begin());
      auto sentAt = TimePoint{};
      if constexpr (RefreshSeconds > 0)
        sentAt = Clock::now();
      sent.push_back({std::string(path), std::string(companionPath), std::string(bytes), sentAt});
    }
    return 1;
  }
};

// Bounded per-key session cooldown using elapsed session time. Callers begin
// before remote I/O and record only after a definitive outcome in the same
// logical session without an intervening reset.
template <std::size_t MaxEntries, typename Clock = CloneElapsedClock>
class CloneSessionCooldown {
  static_assert(MaxEntries > 0);
  using TimePoint = typename Clock::time_point;
  struct Entry {
    std::string key;
    TimePoint recordedAt;
  };

  static bool fresh(TimePoint recordedAt, int cooldownSeconds) {
    if (cooldownSeconds <= 0)
      return false;
    const auto elapsed = Clock::now() - recordedAt;
    return elapsed >= TimePoint::duration::zero() &&
           elapsed < std::chrono::seconds(cooldownSeconds);
  }

  std::mutex mutex;
  std::vector<Entry> entries;
  uint64_t generation = 0;
  uint64_t resetEpoch = 0;

public:
  struct Token {
    uint64_t generation = 0;
    uint64_t resetEpoch = 0;
    bool skip = false;
  };

  void reset() {
    std::lock_guard lock(mutex);
    ++resetEpoch;
    entries.clear();
  }

  Token begin(uint64_t current, std::string_view key, int cooldownSeconds) {
    std::lock_guard lock(mutex);
    if (current != generation) {
      generation = current;
      entries.clear();
    }
    if (current != 0) {
      const auto it = std::find_if(entries.begin(), entries.end(),
          [&](const Entry &item) { return item.key == key; });
      if (it != entries.end()) {
        if (fresh(it->recordedAt, cooldownSeconds))
          return {current, resetEpoch, true};
        entries.erase(it);
      }
    }
    return {current, resetEpoch, false};
  }

  template <typename CurrentGeneration>
  void record(const Token &token, std::string_view key,
              CurrentGeneration currentGeneration) {
    if (token.generation == 0)
      return;
    std::lock_guard lock(mutex);
    if (token.generation != generation ||
        token.generation != currentGeneration() ||
        token.resetEpoch != resetEpoch)
      return;
    const auto it = std::find_if(entries.begin(), entries.end(),
        [&](const Entry &item) { return item.key == key; });
    if (it != entries.end())
      entries.erase(it);
    if (entries.size() == MaxEntries)
      entries.erase(entries.begin());
    entries.push_back({std::string(key), Clock::now()});
  }
};
