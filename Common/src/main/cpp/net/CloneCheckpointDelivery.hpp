#pragma once

#include <algorithm>
#include <cstdint>
#include <mutex>
#include <string>
#include <string_view>
#include <vector>

// Remember only fully acknowledged checkpoint + pointer pairs, on one ICE
// sender generation. This is not a persistent replica cursor.
class CloneCheckpointDelivery {
  struct Entry {
    std::string pointerPath;
    std::string statePath;
    std::string bytes;
  };

  static constexpr std::size_t maxEntries = 32;
  static constexpr std::size_t maxCheckpointBytes = 16 * 1024;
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

  template <typename CurrentGeneration, typename Send>
  bool deliver(uint64_t current, std::string_view pointerPath,
               std::string_view statePath, std::string_view bytes,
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
          [&](const Entry &item) { return item.pointerPath == pointerPath; });
      if (entry != sent.end()) {
        if (entry->statePath == statePath && entry->bytes == bytes)
          return true;
        // A changed pair can partially overwrite the old one before failing.
        // Never allow the old entry to suppress a retry after that point.
        sent.erase(entry);
      }
    }

    if (!send())
      return false;

    std::lock_guard lock(mutex);
    if (current != 0 && current == generation && current == currentGeneration() &&
        epoch == resetEpoch && bytes.size() <= maxCheckpointBytes) {
      if (sent.size() == maxEntries)
        sent.erase(sent.begin());
      sent.push_back({std::string(pointerPath), std::string(statePath), std::string(bytes)});
    }
    return true;
  }
};
