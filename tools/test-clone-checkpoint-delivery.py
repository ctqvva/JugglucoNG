#!/usr/bin/env python3
"""Exercise the production checkpoint sender with an in-memory acknowledged transport."""
from pathlib import Path
import os
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
CPP = ROOT / "Common/src/main/cpp"
source = (CPP / "glucose.cpp").read_text()
start = source.index("bool Connect::sendScanCheckpoint(")
sender = source[start:source.index("//    int histend=", start)]
fixture = r'''
#include <atomic>
#include <cassert>
#include <optional>
#include <utility>
#include "net/CloneCheckpointDelivery.hpp"

using crypt_t = int;
using senddata_t = uint8_t;
#define LOGSTRING(value) ((void)0)

struct Connect {
  CloneCheckpointDelivery cloneCheckpoints;
  std::atomic_bool receiverCommandsEnabled{true};
  bool ice = true;
  uint64_t generation = 1;
  bool resetOnPointer = false, changeGenerationOnPointer = false;
  std::optional<std::string> failPath;
  std::vector<std::pair<std::string, std::string>> writes;
  bool isICE() const { return ice; }
  uint64_t senderConnectionGeneration() const { return generation; }
  bool sendScanCheckpoint(crypt_t *, std::string_view, std::string_view,
                          std::string_view, std::string_view);
  bool senddata(crypt_t *, int offset, const senddata_t *data,
                int count, std::string_view path) {
    assert(offset == 0);
    writes.emplace_back(path, std::string(reinterpret_cast<const char *>(data), count));
    if (path.ends_with("state.lnk")) {
      if (resetOnPointer) cloneCheckpoints.reset();
      if (changeGenerationOnPointer) ++generation;
    }
    return !failPath || *failPath != path;
  }
};
''' + sender + r'''
int main() {
  Connect con;
  constexpr std::string_view file = "sensors/A/state-first";
  constexpr std::string_view link = "sensors/A/state.lnk";
  auto send = [&](std::string_view bytes = "first") {
    return con.sendScanCheckpoint(nullptr, file, bytes, link, "state-first");
  };
  assert(send() && send() && con.writes.size() == 2);
  assert(con.writes[0].first == file && con.writes[0].second == "first");
  assert(con.writes[1].first == link && con.writes[1].second == "state-first");
  assert(send(std::string_view("first\0change", 12)) && con.writes.size() == 4);
  assert(con.sendScanCheckpoint(nullptr, "sensors/A/state-second", "first",
                                link, "state-second") && con.writes.size() == 6);

  con.failPath = link;
  assert(!send() && !send() && con.writes.size() == 10);
  con.failPath.reset();
  assert(send() && send() && con.writes.size() == 12);
  con.failPath = file;
  assert(!send("failed") && con.writes.size() == 13);
  con.failPath.reset();
  assert(send() && con.writes.size() == 15);

  ++con.generation;
  assert(send() && send() && con.writes.size() == 17);
  con.cloneCheckpoints.reset();
  assert(send() && send() && con.writes.size() == 19);
  con.cloneCheckpoints.reset();
  con.resetOnPointer = true;
  assert(send() && send() && con.writes.size() == 23);
  con.resetOnPointer = false;

  con.changeGenerationOnPointer = true;
  assert(send() && send() && con.writes.size() == 27);
  con.changeGenerationOnPointer = false;
  assert(send() && send() && con.writes.size() == 29);
  assert(con.sendScanCheckpoint(nullptr, "sensors/B/state-first", "first",
                                "sensors/B/state.lnk", "state-first"));
  assert(send() && con.writes.size() == 31);

  con.ice = false;
  assert(send() && send() && con.writes.size() == 35);
  con.ice = true;
  con.receiverCommandsEnabled = false;
  assert(send() && send() && con.writes.size() == 39);
  con.receiverCommandsEnabled = true;
  std::string big(16 * 1024 + 1, 'x');
  assert(send(big) && send(big) && con.writes.size() == 43);
}
'''
with tempfile.TemporaryDirectory() as temp:
    src = Path(temp) / "checkpoint.cpp"
    dst = Path(temp) / "checkpoint"
    src.write_text(fixture)
    subprocess.run([os.environ.get("CXX", "clang++"), "-std=c++20", "-Wall", "-Wextra",
                    "-Werror", "-I", str(CPP), str(src), "-o", str(dst)], check=True)
    subprocess.run([str(dst)], check=True)
print("Clone checkpoint delivery cases passed")
