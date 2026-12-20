#pragma once

#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <limits>
#include <string>
#include <string_view>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

// Per-poll-slot 0.1 mg/dL precision sidecar for Wear peer imports.
// Deliberately outside polls.dat/rawpolls.dat/info.dat so the on-disk ScanData
// layout and Clone replication stay unchanged. Not included in pollStorageCapacity()
// or SensorGlucoseData::error().
// All access MUST be serialized by SensorGlucoseData::pollWriteMutex().
struct WearPrecisionEntry {
  uint32_t t;
  uint16_t autoMgdl10;
  uint16_t rawMgdl10;
};
static_assert(sizeof(WearPrecisionEntry) == 8);

class WearSyncedPrecision {
  WearPrecisionEntry *buf_ = nullptr;
  size_t bytes_ = 0;
  size_t count_ = 0;

  static std::string path(std::string_view directory) {
    return std::string(directory) + "/wear-precision.dat";
  }

  void unmap() {
    if (buf_) {
      munmap(buf_, bytes_);
      buf_ = nullptr;
      bytes_ = 0;
      count_ = 0;
    }
  }

  bool ensureMapped(std::string_view directory, size_t minSlots,
                    bool createIfMissing) {
    if (directory.empty())
      return false;
    if (buf_) {
      if (!createIfMissing || count_ >= minSlots)
        return true;
      unmap();
    }
    if (createIfMissing &&
        (minSlots == 0 ||
         minSlots > std::numeric_limits<size_t>::max() /
                        sizeof(WearPrecisionEntry))) {
      return false;
    }
    const std::string filePath = path(directory);
    const int flags = createIfMissing ? (O_RDWR | O_CREAT) : O_RDWR;
    const int fd = open(filePath.c_str(), flags, S_IRUSR | S_IWUSR);
    if (fd < 0)
      return false;
    struct stat st {};
    if (fstat(fd, &st) != 0 || st.st_size < 0) {
      close(fd);
      return false;
    }
    size_t mapBytes = static_cast<size_t>(st.st_size);
    if (createIfMissing) {
      const size_t desiredBytes = minSlots * sizeof(WearPrecisionEntry);
      if (mapBytes < desiredBytes) {
        if (ftruncate(fd, static_cast<off_t>(desiredBytes)) != 0) {
          close(fd);
          return false;
        }
        mapBytes = desiredBytes;
      }
    }
    mapBytes -= mapBytes % sizeof(WearPrecisionEntry);
    if (mapBytes == 0) {
      close(fd);
      return false;
    }
    void *mapped =
        mmap(nullptr, mapBytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    close(fd);
    if (mapped == MAP_FAILED)
      return false;
    buf_ = static_cast<WearPrecisionEntry *>(mapped);
    bytes_ = mapBytes;
    count_ = mapBytes / sizeof(WearPrecisionEntry);
    return true;
  }

public:
  WearSyncedPrecision() = default;
  WearSyncedPrecision(const WearSyncedPrecision &) = delete;
  WearSyncedPrecision &operator=(const WearSyncedPrecision &) = delete;
  ~WearSyncedPrecision() { unmap(); }

  bool openExisting(std::string_view directory) {
    return ensureMapped(directory, 0, false);
  }

  void set(std::string_view directory, size_t slotCapacity, int id,
           uint32_t timestamp, uint16_t autoMgdl10, uint16_t rawMgdl10) {
    if (id < 0 || slotCapacity == 0 ||
        static_cast<size_t>(id) >= slotCapacity) {
      return;
    }
    if (!ensureMapped(directory, slotCapacity, true))
      return;
    if (static_cast<size_t>(id) < count_) {
      buf_[id] = {timestamp, autoMgdl10, rawMgdl10};
    }
  }

  void clearSlot(int id) {
    if (buf_ && id >= 0 && static_cast<size_t>(id) < count_) {
      buf_[id] = {0, 0, 0};
    }
  }

  void clear(std::string_view directory, int id) {
    if (id >= 0 && openExisting(directory)) {
      clearSlot(id);
    }
  }

  void moveSlot(int fromId, int toId) {
    if (!buf_ || fromId == toId)
      return;
    if (toId < 0 || static_cast<size_t>(toId) >= count_)
      return;
    if (fromId >= 0 && static_cast<size_t>(fromId) < count_) {
      buf_[toId] = buf_[fromId];
    } else {
      buf_[toId] = {0, 0, 0};
    }
  }

  void clearAll(std::string_view directory) {
    if (openExisting(directory) && buf_ && count_ > 0) {
      std::memset(buf_, 0, count_ * sizeof(WearPrecisionEntry));
    }
  }

  WearPrecisionEntry readSlot(int id) const {
    if (buf_ && id >= 0 && static_cast<size_t>(id) < count_) {
      return buf_[id];
    }
    return {0, 0, 0};
  }

  static bool matchesAuto(const WearPrecisionEntry &entry, uint32_t timestamp,
                          uint16_t storedMgdl) {
    if (entry.t == 0 || entry.t != timestamp || entry.autoMgdl10 == 0 ||
        storedMgdl == 0) {
      return false;
    }
    if (storedMgdl == 551u && entry.autoMgdl10 >= 5515u &&
        entry.autoMgdl10 < 5520u) {
      return true;
    }
    return std::abs(static_cast<int>(entry.autoMgdl10) -
                    static_cast<int>(storedMgdl) * 10) <= 5;
  }

  static bool matchesRaw(const WearPrecisionEntry &entry, uint32_t timestamp,
                         uint16_t storedRaw, double convfactordL) {
    if (entry.t == 0 || entry.t != timestamp || entry.rawMgdl10 == 0 ||
        storedRaw == 0) {
      return false;
    }
    // compactRawMgdl quantizes to 0.1 mmol/L (~1.80182 mg/dL); allow 2.0 mg/dL.
    return std::abs(static_cast<double>(entry.rawMgdl10) -
                    static_cast<double>(storedRaw) * convfactordL) <= 20.0;
  }
};
