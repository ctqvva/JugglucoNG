// Host tests for the Nightscout upload pass (net/watchserver/nightscoutbacklog.hpp).
//
// The pass is driven the way uploader.cpp drives it, against a server that records every
// request, so what is checked is the order things reach Nightscout in and what a restart, a
// refusal or a flood of live wakes does to the history still waiting.
#include "net/watchserver/nightscoutbacklog.hpp"

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <functional>
#include <map>
#include <latch>
#include <thread>
#include <utility>
#include <vector>

using namespace nightscout_backlog;

#define CHECK(cond)                                                                      \
    do {                                                                                 \
        if (!(cond)) {                                                                   \
            std::fprintf(stderr, "%s:%d: CHECK failed: %s\n", __FILE__, __LINE__, #cond); \
            std::exit(1);                                                                \
        }                                                                                \
    } while (0)

namespace {

constexpr int interval = 60;

struct Sensor {
    std::vector<uint32_t> times;
    int nightiter = 0;
    bool populated = true;
    bool follower = false;
    bool loaded = true;
    bool finished = false;
    uint32_t endtime = 0;
    uint32_t largemaxtime = 0;
    int opens = 0;
};

/* The phone's store, the uploader's settings and a Nightscout that remembers what it got. */
struct World {
    std::vector<Sensor> sensors;
    uint32_t mintime = 0;
    RecentUploads<8> recents;
    bool wake = false; // a live reading is waiting (wakestream)
    int requests = 0;
    int passes = 0;
    int interrupted = 0;
    std::map<std::pair<int, uint32_t>, int> received; // (sensor, time) -> times sent
    std::map<std::pair<int, uint32_t>, int> arrivedAt; // request number of the first arrival
    std::function<void(World &)> afterRequest;
    std::function<bool(const World &)> refuse; // consulted per request
    std::function<bool(const World &)> conflict; // an array request the server rejects as a whole
    int treatmentsOwed = 0;
    std::vector<int> treatmentRequests; // request number of each treatment sent

    explicit World(const std::vector<int> &lengths) {
        for (size_t id = 0; id < lengths.size(); id++) {
            Sensor sensor;
            for (int index = 0; index < lengths[id]; index++)
                sensor.times.push_back(1000000u * (id + 1) + index * interval);
            if (!sensor.times.empty()) {
                sensor.endtime = sensor.times.back();
                sensor.largemaxtime = sensor.times.front() + 15u * 24u * 60u * 60u;
            }
            sensors.push_back(std::move(sensor));
        }
    }

    int last() const { return static_cast<int>(sensors.size()) - 1; }

    SensorSlotMeta inspect(int sensorid) const {
        SensorSlotMeta meta{};
        if (sensorid < 0 || sensorid >= static_cast<int>(sensors.size()))
            return meta;
        const Sensor &s = sensors[sensorid];
        meta.populated = s.populated;
        meta.follower = s.follower;
        return meta;
    }

    Sensor &openSensor(int sensorid) {
        Sensor &s = sensors[sensorid];
        if (!s.loaded) {
            s.loaded = true;
            s.opens++;
        }
        return s;
    }

    void appendLive(int sensorid) {
        auto &sensor = sensors[sensorid];
        auto &times = sensor.times;
        const uint32_t next = times.empty() ? std::max(mintime + interval, 1000000u) : times.back() + interval;
        times.push_back(next);
        sensor.loaded = true;
        sensor.finished = false;
        sensor.endtime = next;
        wake = true;
    }

    bool send(int sensorid, uint32_t time) {
        requests++;
        if (refuse && refuse(*this))
            return false;
        const auto key = std::make_pair(sensorid, time);
        received[key]++;
        arrivedAt.emplace(key, requests);
        if (afterRequest)
            afterRequest(*this);
        return true;
    }

    /* Every treatment waiting, one request after another, as the journal upload does. */
    void sendTreatments() {
        while (treatmentsOwed > 0) {
            treatmentsOwed--;
            requests++;
            treatmentRequests.push_back(requests);
        }
    }

    bool uploadRecent(int sensorid) {
        const auto &times = sensors[sensorid].times;
        for (int iter = static_cast<int>(times.size()) - 1; iter >= 0; --iter) {
            if (times[iter] <= mintime)
                continue;
            // Not pruned: the newest reading is far ahead of the cursor, which releases the ranges.
            if (recents.covered(sensorid, times[iter]))
                return true;
            if (!send(sensorid, times[iter]))
                return false;
            const uint32_t before = (iter > 0 && times[iter - 1] > mintime) ? times[iter - 1] : 0;
            recents.remember(sensorid, times[iter], before);
            return true;
        }
        return true;
    }

    int duplicates() const {
        int total = 0;
        for (const auto &entry : received)
            total += entry.second - 1;
        return total;
    }

    bool everythingSent() const {
        for (size_t id = 0; id < sensors.size(); id++) {
            if (!sensors[id].populated || sensors[id].follower)
                continue;
            for (uint32_t time : sensors[id].times)
                if (time > mintime && !received.count({static_cast<int>(id), time}))
                    return false;
        }
        return true;
    }

    /* A new process: the cursors are stored, the rest of what the uploader knew is not. */
    void restart() {
        recents.clear();
        wake = false;
        for (auto &sensor : sensors)
            sensor.loaded = false;
    }

    /* Explicit Resend (reset() in uploader.cpp): resets every sensor cursor and loads slots. */
    void resendReset() {
        recents.clear();
        for (int id = 0; id <= last(); id++) {
            if (sensors[id].populated) {
                openSensor(id).nightiter = 0;
            }
        }
    }
};

/* uploadCGM3(): one request per reading. */
Pass passV3(World &world, bool prioritizeRecent) {
    world.passes++;
    return sweepSensors(
        world.last(),
        [&](const int sensorid) { return world.inspect(sensorid); },
        [&](const int sensorid) -> Turn {
            Sensor &sensor = world.openSensor(sensorid);
            if (!sensor.populated || sensor.follower)
                return Turn::idle;
            const int len = static_cast<int>(sensor.times.size());
            if (len == 0)
                return Turn::idle;
            const int left = len - sensor.nightiter;
            if (left <= 0)
                return Turn::idle;
            const uint32_t maxTail = maxValidTimeInRange(
                sensor.nightiter, len, [&](const int pos) { return sensor.times[pos]; });
            if (maxTail <= world.mintime)
                return Turn::idle;
            if (prioritizeRecent && left > 1 && !world.uploadRecent(sensorid))
                return Turn::failed;
            return drainEach(
                sensor.nightiter, len, [&] { return sensor.nightiter; },
                [&](const int pos) -> Item {
                    const uint32_t time = sensor.times[pos];
                    if (time <= world.mintime)
                        return Item::skip;
                    world.recents.prune(sensorid, time);
                    if (world.recents.covered(sensorid, time))
                        return Item::covered;
                    return world.send(sensorid, time) ? Item::sent : Item::refused;
                },
                [&](const int next) { sensor.nightiter = std::max(sensor.nightiter, next); },
                [&] { return world.wake; });
        });
}

/* uploadCGM(): one request per chunk of up to 40, then 120, readings. */
Pass passV1(World &world, bool prioritizeRecent) {
    world.passes++;
    return sweepSensors(
        world.last(),
        [&](const int sensorid) { return world.inspect(sensorid); },
        [&](const int sensorid) -> Turn {
            Sensor &sensor = world.openSensor(sensorid);
            if (!sensor.populated || sensor.follower)
                return Turn::idle;
            const int len = static_cast<int>(sensor.times.size());
            if (len == 0)
                return Turn::idle;
            const int left = len - sensor.nightiter;
            if (left <= 0)
                return Turn::idle;
            const uint32_t maxTail = maxValidTimeInRange(
                sensor.nightiter, len, [&](const int pos) { return sensor.times[pos]; });
            if (maxTail <= world.mintime)
                return Turn::idle;
            if (prioritizeRecent && left > 1 && !world.uploadRecent(sensorid))
                return Turn::failed;
            return drainChunks(
                sensor.nightiter, len, [&] { return sensor.nightiter; },
                [](const int pos) { return pos < 120 ? 40 : 120; },
                [&](const int pos, const int end) -> Chunk {
                    std::vector<uint32_t> batch;
                    for (int iter = pos; iter < end; iter++) {
                        const uint32_t time = sensor.times[iter];
                        if (time <= world.mintime)
                            continue;
                        world.recents.prune(sensorid, time);
                        if (!world.recents.covered(sensorid, time))
                            batch.push_back(time);
                    }
                    if (batch.empty())
                        return Chunk::nothing;
                    // The chunk is one request, and nothing in it is stored unless it is accepted.
                    world.requests++;
                    if (world.refuse && world.refuse(world))
                        return Chunk::refused;
                    if (world.conflict && world.conflict(world))
                        return Chunk::conflict;
                    for (const uint32_t time : batch) {
                        world.received[{sensorid, time}]++;
                        world.arrivedAt.emplace(std::make_pair(sensorid, time), world.requests);
                    }
                    if (world.afterRequest)
                        world.afterRequest(world);
                    return Chunk::sent;
                },
                [&](const int pos, const int end) -> Turn {
                    // uploadV1ChunkIndividually(): the same readings, a request each.
                    return drainEach(
                        pos, end, [&] { return sensor.nightiter; },
                        [&](const int at) -> Item {
                            const uint32_t time = sensor.times[at];
                            if (time <= world.mintime)
                                return Item::skip;
                            world.recents.prune(sensorid, time);
                            if (world.recents.covered(sensorid, time))
                                return Item::covered;
                            return world.send(sensorid, time) ? Item::sent : Item::refused;
                        },
                        [&](const int next) { sensor.nightiter = std::max(sensor.nightiter, next); },
                        [&] { return world.wake; });
                },
                [&](const int next) { sensor.nightiter = std::max(sensor.nightiter, next); },
                [&] { return world.wake; });
        });
}

using PassFn = Pass (*)(World &, bool);

/* The uploader thread: take the wake, run a pass, and run again at once if it gave way.
   A refused pass would wait a quarter of an hour; here it simply goes again. `asked` are
   the wakes the first pass starts with, as a Resend or a journal entry would raise them. After the pass the treatments go out if it let them. */
constexpr std::uintptr_t wakeStream = 1, wakeNums = 4, wakeAll = 8, wakeTreatments = 1024;
constexpr std::uintptr_t glucoseWakes = wakeStream | wakeAll;
constexpr std::uintptr_t treatmentWakes = wakeNums | wakeAll | wakeTreatments;

void runUntilQuiet(World &world, PassFn pass, int maxPasses = 2000000, std::uintptr_t asked = wakeAll) {
    std::uintptr_t retry = 0;
    while (world.passes < maxPasses) {
        const std::uintptr_t current = (world.wake ? wakeStream : 0) | retry | asked;
        world.wake = false;
        asked = 0;
        const Pass result = (current & glucoseWakes) ? pass(world, current & wakeStream) : Pass::done;
        if (mayUploadAside(result) && (current & treatmentWakes))
            world.sendTreatments();
        retry = carriedAfter(result, current, glucoseWakes, treatmentWakes);
        if (result == Pass::interrupted)
            world.interrupted++;
        if (result == Pass::done && !world.wake)
            return;
    }
    CHECK(!"the uploader never came to rest");
}

// ---------------------------------------------------------------------------------------

void liveReadingDoesNotWaitForTheBacklog(PassFn pass) {
    // The report: the newest sensor is done, four older ones have a long history still to send.
    World world({2000, 2000, 2000, 2000, 2000});
    world.sensors[4].nightiter = 2000;
    for (uint32_t time : world.sensors[4].times)
        world.received[{4, time}] = 1;
    uint32_t liveTime = 0;
    int injectedAt = 0;
    world.afterRequest = [&](World &w) {
        // A third of the way into the backlog.
        if (!liveTime && w.received.size() >= 2000 + 2600) {
            w.appendLive(4);
            liveTime = w.sensors[4].times.back();
            injectedAt = w.requests;
        }
    };

    runUntilQuiet(world, pass);

    CHECK(liveTime != 0);
    const int arrived = world.arrivedAt.at({4, liveTime});
    CHECK(arrived <= injectedAt + 1); // the next request, not the end of the backlog
    CHECK(world.everythingSent());
    CHECK(world.duplicates() == 0);
    CHECK(world.interrupted == 1);
}

void liveReadingsOnASensorWithItsOwnBacklog(PassFn pass, int every) {
    // A new server: the sensor that is live is itself 3000 readings behind.
    World world({1000, 1000, 3000});
    std::vector<std::pair<int, uint32_t>> live; // request at injection, time
    world.afterRequest = [&](World &w) {
        if (w.requests % every == 0 && live.size() < 8) {
            w.appendLive(2);
            live.push_back({w.requests, w.sensors[2].times.back()});
        }
    };

    runUntilQuiet(world, pass);

    CHECK(live.size() == 8);
    CHECK(world.interrupted >= 8);
    for (const auto &entry : live)
        CHECK(world.arrivedAt.at({2, entry.second}) <= entry.first + 1);
    CHECK(world.everythingSent());
    // Each live reading follows the one before it, so they were one covered range and the
    // cursor stepped over all of them.
    CHECK(world.duplicates() == 0);
}

void historyFinishesUnderLiveWakes(PassFn pass, int every) {
    World world({1500, 1500, 1500, 1500});
    int injected = 0;
    world.afterRequest = [&](World &w) {
        if (injected < 200 && w.requests % every == 0) {
            w.appendLive(3);
            injected++;
        }
    };

    runUntilQuiet(world, pass);

    CHECK(injected > 0);
    CHECK(world.everythingSent());
    // More than one reading in a single pass leaves a gap, and the range sent ahead of the
    // cursor only ever follows its own end. The reading the gap skipped is then sent by the
    // cursor, and the earlier ones may go again: never lost, at most once more each.
    CHECK(world.duplicates() <= injected);
}

void oldSensorsAreNotStrandedByAnInterruption(PassFn pass) {
    // Interrupted while on sensor 2: sensors 1 and 0 are older and not yet visited. Raising
    // nightsensor to 2 would leave them for good.
    World world({500, 500, 500, 500});
    world.sensors[3].nightiter = 500;
    for (uint32_t time : world.sensors[3].times)
        world.received[{3, time}] = 1;
    bool injected = false;
    world.afterRequest = [&](World &w) {
        if (!injected && w.sensors[2].nightiter >= 20) {
            injected = true;
            w.appendLive(3);
        }
    };

    runUntilQuiet(world, pass);

    CHECK(injected);
    CHECK(world.everythingSent());
}

void aRefusalLeavesTheLowerBoundAlone(PassFn pass) {
    // The newest sensor has one reading to send, then the next one down is refused before it
    // sends anything: the case where the bound used to be raised past a sensor not yet done.
    World world({400, 400, 400});
    world.sensors[2].nightiter = 399;
    for (int id = 0; id <= 2; id++)
        for (uint32_t time : world.sensors[id].times)
            if (id == 2 && time == world.sensors[2].times.back())
                continue;
            else if (id == 2)
                world.received[{id, time}] = 1;
    bool refused = false;
    world.refuse = [&](const World &w) {
        if (!refused && w.requests == 2) {
            refused = true;
            return true;
        }
        return false;
    };

    const Pass first = pass(world, false);

    CHECK(first == Pass::failed);
    CHECK(world.received.count({2, world.sensors[2].times.back()}) == 1);

    runUntilQuiet(world, pass);
    CHECK(world.everythingSent());
}

void aRestartKeepsTheCursors(PassFn pass) {
    World world({800, 800, 800});
    std::vector<uint32_t> live;
    world.afterRequest = [&](World &w) {
        if (w.requests % 90 == 0 && live.size() < 6) {
            w.appendLive(2);
            live.push_back(w.sensors[2].times.back());
        }
    };
    // The process dies once about a third of the readings are out: after that nothing gets
    // through. The pass that hits it ends failed, which leaves the stored state as a death
    // at that moment would.
    world.refuse = [](const World &w) { return w.received.size() >= 1000; };
    bool died = false;
    while (!died) {
        const bool prioritize = world.wake;
        world.wake = false;
        const Pass result = pass(world, prioritize);
        died = result == Pass::failed;
        CHECK(result != Pass::done || world.wake); // it must not have finished first
    }
    CHECK(!world.everythingSent());
    const int sentBefore = static_cast<int>(world.received.size());

    world.refuse = nullptr;
    world.afterRequest = nullptr;
    world.restart();
    runUntilQuiet(world, pass);

    CHECK(world.everythingSent());
    CHECK(static_cast<int>(world.received.size()) > sentBefore);
    // What a restart forgets is which readings were sent ahead of the cursor: those may go
    // twice. Nothing else may.
    CHECK(world.duplicates() <= static_cast<int>(live.size()));
}

void aFloodOfWakesStillMakesProgress(PassFn pass) {
    // A wake after every single request: each pass must still move the history on.
    World world({300, 300, 300});
    world.afterRequest = [&](World &w) {
        w.wake = true;
    };
    runUntilQuiet(world, pass, 100000);
    CHECK(world.everythingSent());
}

void aPassWithNothingWaitingRunsToTheEnd(PassFn pass) {
    World world({600, 600, 600});
    runUntilQuiet(world, pass);
    CHECK(world.passes == 1);
    CHECK(world.interrupted == 0);
    CHECK(world.everythingSent());
    CHECK(world.duplicates() == 0);
}

void treatmentsWaitForTheLiveReading(PassFn pass, std::uintptr_t asked) {
    // A Resend or a journal entry with 400 treatments owed, behind a long history. They go
    // one request after another, so the reading that arrives meanwhile must not wait for them.
    World world({1500, 1500});
    world.sensors[1].nightiter = 1500;
    for (uint32_t time : world.sensors[1].times)
        world.received[{1, time}] = 1;
    world.treatmentsOwed = 400;
    uint32_t liveTime = 0;
    int injectedAt = 0;
    world.afterRequest = [&](World &w) {
        if (!liveTime && w.received.size() >= 1500 + 600) {
            w.appendLive(1);
            liveTime = w.sensors[1].times.back();
            injectedAt = w.requests;
        }
    };

    runUntilQuiet(world, pass, 2000000, wakeStream | asked);

    CHECK(liveTime != 0);
    CHECK(world.interrupted >= 1);
    CHECK(world.arrivedAt.at({1, liveTime}) <= injectedAt + 1);
    // Still owed after the pass that gave way, and all sent once the history is out.
    CHECK(world.everythingSent());
    CHECK(world.treatmentsOwed == 0);
    CHECK(world.treatmentRequests.size() == 400);
    CHECK(world.treatmentRequests.front() > world.arrivedAt.at({1, liveTime}));
}

void aConflictingChunkGivesWayBetweenItsReadings() {
    // The server rejects the first array as a whole (a reading in it is already there), so its
    // 40 readings go one by one. A live reading that arrives among them is not for the 35 left.
    World world({300, 300});
    uint32_t liveTime = 0;
    int injectedAt = 0;
    world.conflict = [](const World &w) { return w.requests == 1; };
    world.afterRequest = [&](World &w) {
        if (!liveTime && w.requests == 6) {
            w.appendLive(1);
            liveTime = w.sensors[1].times.back();
            injectedAt = w.requests;
        }
    };

    runUntilQuiet(world, &passV1);

    CHECK(liveTime != 0);
    CHECK(world.arrivedAt.at({1, liveTime}) <= injectedAt + 1);
    CHECK(world.interrupted == 1);
    CHECK(world.everythingSent());
    // The five that went before the live reading were stored as they went: none twice.
    CHECK(world.duplicates() == 0);
}

void aConflictingChunkIsStillSentWhenNothingWaits() {
    World world({300, 300});
    world.conflict = [](const World &w) { return w.requests == 1; };
    runUntilQuiet(world, &passV1);
    CHECK(world.passes == 1);
    CHECK(world.interrupted == 0);
    CHECK(world.everythingSent());
    CHECK(world.duplicates() == 0);
}

void aRefusalWhileSendingOneByOneLeavesTheCursorAtTheReading() {
    World world({300, 300});
    world.conflict = [](const World &w) { return w.requests == 1; };
    world.refuse = [](const World &w) { return w.requests == 9; };
    const Pass first = passV1(world, false);
    CHECK(first == Pass::failed);
    // Request 1 was the array, 2..8 stored seven readings, 9 was refused.
    CHECK(world.sensors[1].nightiter == 7);
    world.refuse = nullptr;
    runUntilQuiet(world, &passV1);
    CHECK(world.everythingSent());
    CHECK(world.duplicates() == 0);
}

void liveReadingsAfterAGapAreNotSentTwice(PassFn pass, int every) {
    // The live sensor is 6000 readings behind. Two readings arrive at a time and only the
    // newest goes ahead, so each leaves a range of its own with an unsent reading before it.
    // The cursor must step over every one of them.
    World world({6000});
    int injections = 0;
    world.afterRequest = [&](World &w) {
        if (injections < 20 && w.requests % every == 0) {
            w.appendLive(0);
            w.appendLive(0);
            injections++;
        }
    };

    runUntilQuiet(world, pass);

    CHECK(injections >= 10); // the array upload has far fewer requests to inject on
    CHECK(world.everythingSent());
    CHECK(world.duplicates() == 0);
}

// ---------------------------------------------------------------------------------------

void nonmonotonicSensorOrderingDoesNotSkipLowerSlot(PassFn pass) {
    // Reproduces the 1.3.3-Alpha incident shape:
    //   slot 0: newer sensor (started Nov 17, readings within 30d window, marked finished)
    //   slot 1: ancient unloaded finished sensor (Sep, outside 30d window)
    //   slot 2: older sensor spanning the 30d cutoff (what firstafter(mintime) returned as 2)
    //   slot 3: newest-slot sensor (Nov 17..30)
    // Previously, firstafter(mintime) returned 2 and sweep(3, 2) skipped slot 0 permanently.
    constexpr uint32_t day = 24u * 60u * 60u;
    constexpr uint32_t mintime = 1793881767u; // Nov 5
    World world({});
    world.mintime = mintime;

    // Slot 0: started Nov 17 (after slot 2), active/recent readings up to Dec 5, finished=1.
    Sensor slot0;
    slot0.loaded = false;
    slot0.finished = true;
    slot0.largemaxtime = mintime + 28u * day;
    for (int i = 0; i < 60; i++)
        slot0.times.push_back(mintime + 29u * day + i * interval);
    slot0.endtime = slot0.times.back();

    // Slot 1: ancient Sep sensor, unloaded and well outside the 30d window.
    Sensor slot1;
    slot1.loaded = false;
    slot1.finished = true;
    slot1.endtime = mintime - 42u * day;
    slot1.largemaxtime = mintime - 41u * day;
    for (int i = 0; i < 30; i++)
        slot1.times.push_back(mintime - 43u * day + i * interval);

    // Slot 2: spans the 30d boundary (half <= mintime, half > mintime).
    Sensor slot2;
    slot2.loaded = false;
    slot2.finished = true;
    slot2.largemaxtime = mintime + 13u * day;
    for (int i = 0; i < 20; i++)
        slot2.times.push_back(mintime - (20 - i) * interval);
    for (int i = 1; i <= 40; i++)
        slot2.times.push_back(mintime + i * interval);
    slot2.endtime = slot2.times.back();

    // Slot 3: Nov 17..30.
    Sensor slot3;
    slot3.loaded = false;
    slot3.finished = true;
    slot3.largemaxtime = mintime + 28u * day;
    for (int i = 0; i < 50; i++)
        slot3.times.push_back(mintime + 18u * day + i * interval);
    slot3.endtime = slot3.times.back();

    world.sensors = {slot0, slot1, slot2, slot3};

    runUntilQuiet(world, pass);

    CHECK(world.everythingSent());
    CHECK(world.duplicates() == 0);
    // Slot 0 (lower numeric slot than chronological boundary slot 2) must be uploaded.
    for (uint32_t t : world.sensors[0].times)
        CHECK(world.received.count({0, t}) == 1);
    // Slot 1's readings are all <= mintime so none are sent.
    for (uint32_t t : world.sensors[1].times)
        CHECK(world.received.count({1, t}) == 0);
    // Slot 2's pre-window readings must stay excluded; in-window readings must be uploaded.
    for (uint32_t t : world.sensors[2].times)
        CHECK(world.received.count({2, t}) == (t > mintime ? 1u : 0u));
}

void explicitResendReconsidersLowerSlotAfterNonmonotonicOrder(PassFn pass) {
    constexpr uint32_t day = 24u * 60u * 60u;
    constexpr uint32_t mintime = 1793881767u;
    World world({});
    world.mintime = mintime;

    Sensor slot0;
    slot0.loaded = false;
    slot0.finished = true;
    slot0.largemaxtime = mintime + 28u * day;
    for (int i = 0; i < 45; i++)
        slot0.times.push_back(mintime + 29u * day + i * interval);
    slot0.endtime = slot0.times.back();

    Sensor slot1;
    slot1.loaded = false;
    slot1.finished = true;
    slot1.endtime = mintime - 42u * day;
    slot1.largemaxtime = mintime - 41u * day;
    for (int i = 0; i < 20; i++)
        slot1.times.push_back(mintime - 43u * day + i * interval);

    Sensor slot2;
    slot2.loaded = false;
    slot2.finished = true;
    slot2.largemaxtime = mintime + 13u * day;
    for (int i = 0; i < 10; i++)
        slot2.times.push_back(mintime - (10 - i) * interval);
    for (int i = 1; i <= 35; i++)
        slot2.times.push_back(mintime + i * interval);
    slot2.endtime = slot2.times.back();

    Sensor slot3;
    slot3.loaded = false;
    slot3.finished = true;
    slot3.largemaxtime = mintime + 28u * day;
    for (int i = 0; i < 40; i++)
        slot3.times.push_back(mintime + 18u * day + i * interval);
    slot3.endtime = slot3.times.back();

    world.sensors = {slot0, slot1, slot2, slot3};
    runUntilQuiet(world, pass);
    CHECK(world.everythingSent());

    // Explicit Resend resets every sensor's nightiter and re-runs the full sweep.
    world.resendReset();
    world.received.clear();
    runUntilQuiet(world, pass);

    CHECK(world.everythingSent());
    CHECK(world.duplicates() == 0);
    for (uint32_t t : world.sensors[0].times)
        CHECK(world.received.count({0, t}) == 1);
    for (uint32_t t : world.sensors[1].times)
        CHECK(world.received.count({1, t}) == 0);
}

void reactivatedOrLateHistoryLowerSlotIsReconsidered(PassFn pass) {
    // Pass 1: slot 0 is idle (no data yet), slot 1 is an extended-life sensor past its nominal
    // largemaxtime that is currently caught up, slot 2 uploads and finishes (previously raising
    // nightsensor to 2).
    // Pass 2: slot 0 receives late history / live readings and slot 1 (extended-life, even after
    // restart with finished=false) receives a new reading. Both must be uploaded without resending
    // anything from slot 2.
    constexpr uint32_t day = 24u * 60u * 60u;
    constexpr uint32_t mintime = 1793881767u;
    World world({});
    world.mintime = mintime;

    Sensor slot0; // initially empty
    slot0.loaded = false;
    slot0.finished = false;
    slot0.endtime = 0;
    slot0.largemaxtime = mintime + 14u * day;

    Sensor slot1; // extended-life sensor whose activation date is > 30 days ago
    slot1.loaded = false;
    slot1.finished = false;
    slot1.largemaxtime = mintime - 5u * day; // nominal end > 30d ago
    for (int i = 0; i < 10; i++)
        slot1.times.push_back(mintime + 10u * day + i * interval);
    slot1.endtime = slot1.times.back();
    slot1.nightiter = 10; // already caught up

    Sensor slot2;
    slot2.loaded = false;
    slot2.finished = false;
    slot2.largemaxtime = mintime + 20u * day;
    for (int i = 0; i < 50; i++)
        slot2.times.push_back(mintime + 15u * day + i * interval);
    slot2.endtime = slot2.times.back();

    world.sensors = {slot0, slot1, slot2};
    for (uint32_t t : world.sensors[1].times)
        world.received[{1, t}] = 1;

    runUntilQuiet(world, pass);
    CHECK(world.everythingSent());
    const int requestsAfterPass1 = world.requests;

    // Simulate process restart, then late readings arrive on lower-index slots 0 and 1.
    world.restart();
    const uint32_t late0 = mintime + 25u * day;
    world.sensors[0].times.push_back(late0);
    world.sensors[0].endtime = late0;
    world.sensors[0].loaded = true;

    const uint32_t ext1 = mintime + 26u * day;
    world.sensors[1].times.push_back(ext1);
    world.sensors[1].endtime = ext1;
    // Leave slot 1 unloaded with finished=false and largemaxtime <= mintime to verify restart safety.
    world.sensors[1].loaded = false;

    runUntilQuiet(world, pass);

    CHECK(world.received.count({0, late0}) == 1);
    CHECK(world.received.count({1, ext1}) == 1);
    CHECK(world.everythingSent());
    CHECK(world.duplicates() == 0); // slot 2 was NOT resent
    CHECK(world.requests > requestsAfterPass1);
}

void completedSensorCursorPreservedAcrossPasses(PassFn pass) {
    World world({20, 40, 60});
    runUntilQuiet(world, pass);
    CHECK(world.everythingSent());
    CHECK(world.duplicates() == 0);
    const int requestsBefore = world.requests;

    // A quiet pass reconsiders all slots via their persisted nightiter and sends 0 requests.
    CHECK(pass(world, false) == Pass::done);
    CHECK(world.requests == requestsBefore);

    // One new reading on slot 0 sends only that reading; slots 1 and 2 resend nothing.
    world.appendLive(0);
    runUntilQuiet(world, pass);
    CHECK(world.requests == requestsBefore + 1);
    CHECK(world.everythingSent());
    CHECK(world.duplicates() == 0);
}

void nonmonotonicPollTimestampsWithinSingleSensor(PassFn pass) {
    // Regression for P1: storage positions within one sensor are not guaranteed monotonic
    // (e.g. indexed poll writes or clock jumps). Having the final storage slot <= mintime
    // must NOT exclude earlier storage positions containing eligible (> mintime) readings.
    constexpr uint32_t mintime = 1793881767u;
    for (const bool prioritize : {false, true}) {
        World world({});
        world.mintime = mintime;

        Sensor s;
        s.times = {
            mintime - 300u,
            mintime + 600u,  // eligible
            0u,              // invalid/empty hole
            mintime + 1200u, // eligible
            mintime - 120u,  // nonmonotonic final storage slot <= mintime
        };
        world.sensors = {s};

        CHECK(pass(world, prioritize) == Pass::done);

        CHECK(world.received.count({0, mintime + 600u}) == 1);
        CHECK(world.received.count({0, mintime + 1200u}) == 1);
        CHECK(world.received.count({0, mintime - 300u}) == 0);
        CHECK(world.received.count({0, mintime - 120u}) == 0);
        CHECK(world.received.count({0, 0u}) == 0);
        CHECK(world.duplicates() == 0);
    }
}

void staleRosterMetadataAfterRestartStillUploadsEligiblePolls(PassFn pass) {
    // Regression for P2: after a restart, a sensor may have stale sensors.dat metadata
    // (finished=true, endtime <= mintime, largemaxtime <= mintime) while its persisted
    // polls.dat holds eligible readings > mintime (e.g. extended-life sensor marked finished
    // without refreshing endtime, restored backup, or historically corrected/rewound sensor).
    constexpr uint32_t day = 24u * 60u * 60u;
    constexpr uint32_t mintime = 1793881767u;
    World world({});
    world.mintime = mintime;

    // Slot 0: stale metadata (finished + endtime & largemaxtime > 30d old), yet persisted
    // polls contain eligible readings > mintime with nightiter rewound to 0.
    Sensor slot0;
    slot0.finished = true;
    slot0.endtime = mintime - 40u * day;
    slot0.largemaxtime = mintime - 39u * day;
    slot0.times = {
        mintime - 41u * day,
        mintime + 20u * day,
        mintime + 20u * day + interval,
    };
    slot0.nightiter = 0;

    // Slot 1: already caught-up newer sensor whose acknowledged readings must not be resent.
    Sensor slot1;
    slot1.finished = false;
    slot1.largemaxtime = mintime + 28u * day;
    for (int i = 0; i < 20; i++)
        slot1.times.push_back(mintime + 15u * day + i * interval);
    slot1.endtime = slot1.times.back();
    slot1.nightiter = 20;

    world.sensors = {slot0, slot1};
    for (uint32_t t : world.sensors[1].times)
        world.received[{1, t}] = 1;

    // Simulate process restart (all sensors unloaded).
    world.restart();
    CHECK(!world.sensors[0].loaded);

    runUntilQuiet(world, pass);

    CHECK(world.sensors[0].opens == 1);
    CHECK(world.received.count({0, mintime + 20u * day}) == 1);
    CHECK(world.received.count({0, mintime + 20u * day + interval}) == 1);
    CHECK(world.received.count({0, mintime - 41u * day}) == 0);
    CHECK(world.everythingSent());
    CHECK(world.duplicates() == 0);
}

void slotDecisionAndSweepRules() {
    // Empty slot is skipped without opening.
    CHECK(decideSlot(SensorSlotMeta{.populated = false}) == SlotDecision::skipEmpty);
    // Nightscout follower (NSF-*) is skipped without opening.
    CHECK(decideSlot(SensorSlotMeta{.populated = true, .follower = true}) == SlotDecision::skipFollower);
    // Any populated non-follower slot is included (stale roster metadata cannot exclude it).
    CHECK(decideSlot(SensorSlotMeta{.populated = true, .follower = false}) == SlotDecision::include);

    // maxValidTimeInRange finds the true maximum across nonmonotonic storage positions.
    {
        const std::vector<uint32_t> empty{};
        CHECK(maxValidTimeInRange(0, 0, [&](int i) { return empty[i]; }) == 0u);
        const std::vector<uint32_t> nonmono{500u, 2000u, 0u, 1500u, 100u};
        CHECK(maxValidTimeInRange(0, 5, [&](int i) { return nonmono[i]; }) == 2000u);
        CHECK(maxValidTimeInRange(2, 5, [&](int i) { return nonmono[i]; }) == 1500u);
        CHECK(maxValidTimeInRange(4, 5, [&](int i) { return nonmono[i]; }) == 100u);
    }

    // sweepSensors visits eligible slots from last down to 0 and skips empty/follower slots.
    {
        std::vector<int> visited;
        std::vector<std::pair<int, SlotDecision>> skipped;
        const auto pass = sweepSensors(
            3,
            [](int id) {
                if (id == 2)
                    return SensorSlotMeta{.populated = true, .follower = true};
                if (id == 1)
                    return SensorSlotMeta{.populated = false};
                return SensorSlotMeta{.populated = true};
            },
            [&](int id) {
                visited.push_back(id);
                return Turn::idle;
            },
            [&](int id, const SensorSlotMeta &, SlotDecision decision) {
                skipped.push_back({id, decision});
            });
        CHECK(pass == Pass::done);
        CHECK((visited == std::vector<int>{3, 0}));
        CHECK(skipped.size() == 2);
        CHECK(skipped[0].first == 2 && skipped[0].second == SlotDecision::skipFollower);
        CHECK(skipped[1].first == 1 && skipped[1].second == SlotDecision::skipEmpty);
    }
    // Stops immediately on interruption or failure without visiting lower slots in that pass.
    {
        std::vector<int> visited;
        const auto pass = sweepSensors(
            3, [](int) { return SensorSlotMeta{.populated = true}; },
            [&](int id) {
                visited.push_back(id);
                return id == 2 ? Turn::interrupted : Turn::busy;
            });
        CHECK(pass == Pass::interrupted);
        CHECK((visited == std::vector<int>{3, 2}));
    }
    {
        std::vector<int> visited;
        const auto pass = sweepSensors(
            3, [](int) { return SensorSlotMeta{.populated = true}; },
            [&](int id) {
                visited.push_back(id);
                return id == 2 ? Turn::failed : Turn::busy;
            });
        CHECK(pass == Pass::failed);
        CHECK((visited == std::vector<int>{3, 2}));
    }
}

void carriedWakes() {
    constexpr std::uintptr_t stream = 1, nums = 4, all = 8, end = 64, journal = 1024;
    constexpr std::uintptr_t glucose = glucoseWakes, aside = treatmentWakes;
    // Done: nothing is owed.
    CHECK(carriedAfter(Pass::done, stream | all | journal, glucose, aside) == 0);
    // Refused: the glucose is tried again; the treatments have their own back-off.
    CHECK(carriedAfter(Pass::failed, stream | journal, glucose, aside) == stream);
    // Gave way: the glucose is owed, and so is whatever was pushed aside for the live reading.
    CHECK(carriedAfter(Pass::interrupted, all | journal, glucose, aside) == (all | journal));
    CHECK(carriedAfter(Pass::interrupted, stream | nums, glucose, aside) == (stream | nums));
    CHECK(carriedAfter(Pass::interrupted, stream | end, glucose, aside) == stream);
    // Only a pass that gave way holds treatments and the device status back.
    CHECK(mayUploadAside(Pass::done));
    CHECK(mayUploadAside(Pass::failed));
    CHECK(!mayUploadAside(Pass::interrupted));
}

void recentRanges() {
    RecentUploads<4> recents;
    CHECK(!recents.covered(0, 100));
    recents.remember(0, 100, 40);
    CHECK(recents.covered(0, 100));
    CHECK(!recents.covered(0, 101));
    CHECK(!recents.covered(1, 100));
    // The next reading directly follows: one range, so the cursor steps over both.
    recents.remember(0, 160, 100);
    CHECK(recents.covered(0, 100) && recents.covered(0, 160));
    // A reading after a gap starts a range of its own: the one in between was never sent. The
    // earlier range stays, for the cursor is still behind it.
    recents.remember(0, 280, 220);
    CHECK(recents.covered(0, 280));
    CHECK(recents.covered(0, 100) && recents.covered(0, 160));
    CHECK(!recents.covered(0, 220));
    // It is the newer range that the next reading extends.
    recents.remember(0, 340, 280);
    CHECK(recents.covered(0, 280) && recents.covered(0, 340));
    // Remembering what is already covered changes nothing.
    recents.remember(0, 160, 100);
    CHECK(recents.covered(0, 100) && recents.covered(0, 160));
    // An unknown predecessor never extends.
    recents.remember(1, 50, 0);
    recents.remember(1, 110, 0);
    CHECK(recents.covered(1, 110) && recents.covered(1, 50));
    CHECK(!recents.covered(1, 80));
    // A cursor well past a range releases it, one still behind it does not: each on its own.
    recents.prune(0, 340 + 600);
    CHECK(recents.covered(0, 340));
    CHECK(!recents.covered(0, 100) && !recents.covered(0, 160));
    recents.prune(0, 340 + 601);
    CHECK(!recents.covered(0, 280) && !recents.covered(0, 340));
    // Ids outside the table are ignored rather than trusted.
    recents.remember(-1, 10, 0);
    recents.remember(4, 10, 0);
    CHECK(!recents.covered(-1, 10) && !recents.covered(4, 10));
    recents.remember(2, 10, 0);
    recents.clear();
    CHECK(!recents.covered(2, 10) && !recents.covered(1, 110));
}

void resendIsConsumedBetweenPasses(PassFn pass) {
    World world({300, 300});
    ResetRequest reset;
    CHECK(!reset.take());
    world.afterRequest = [&](World &w) {
        if (w.requests == 3) {
            // Resend lands on the UI thread while a request is in flight. It must not clear
            // recent ranges or rewind progress until this uploader pass is over.
            w.recents.remember(0, 999999999, 0);
            std::thread ui([&] { reset.request(); });
            ui.join();
            CHECK(w.recents.covered(0, 999999999));
        }
    };
    CHECK(pass(world, false) == Pass::done);
    CHECK(world.sensors[1].nightiter == 300);
    CHECK(world.recents.covered(0, 999999999));
    CHECK(reset.take());

    // A second Resend after consumption, even during reset itself, belongs to the next pass.
    std::latch resetting(1), queued(1);
    std::thread ui([&] {
        resetting.wait();
        reset.request();
        queued.count_down();
    });
    resetting.count_down();
    world.resendReset();
    queued.wait();
    ui.join();
    CHECK(!world.recents.covered(0, 999999999));
    CHECK(reset.take());
    CHECK(!reset.take());
    world.afterRequest = nullptr;
    world.received.clear(); // Resend explicitly asks to send history again.
    runUntilQuiet(world, pass);
    CHECK(world.everythingSent());
    CHECK(world.duplicates() == 0);
}

void numsOnlyWakeSendsTreatments() {
    World world({});
    world.treatmentsOwed = 3;
    runUntilQuiet(world, &passV3, 10, wakeNums);
    CHECK(world.passes == 0);
    CHECK(world.treatmentsOwed == 0);
    CHECK(world.treatmentRequests.size() == 3);
}

void recentRangesAreBounded() {
    // A safeguard against a cursor that never arrives: past the limit the oldest range goes,
    // which costs a repeat later and never a reading.
    RecentUploads<1> recents;
    for (uint32_t index = 0; index < 100; index++)
        recents.remember(0, 1000 + index * 200, 0);
    CHECK(recents.covered(0, 1000 + 99 * 200));
    CHECK(recents.covered(0, 1000 + 70 * 200));
    CHECK(!recents.covered(0, 1000));
}

} // namespace

int main() {
    // The v3 upload costs a request per reading, the v1 upload one per chunk of 40 to 120, so
    // "often" is a different number of requests for each.
    struct Mode {
        PassFn pass;
        int often; // live reading every this many requests
        int seldom;
    };
    for (const Mode mode : {Mode{&passV3, 7, 41}, Mode{&passV1, 1, 3}}) {
        liveReadingDoesNotWaitForTheBacklog(mode.pass);
        liveReadingsOnASensorWithItsOwnBacklog(mode.pass, mode.seldom);
        historyFinishesUnderLiveWakes(mode.pass, mode.often);
        historyFinishesUnderLiveWakes(mode.pass, mode.seldom);
        oldSensorsAreNotStrandedByAnInterruption(mode.pass);
        aRefusalLeavesTheLowerBoundAlone(mode.pass);
        aRestartKeepsTheCursors(mode.pass);
        aFloodOfWakesStillMakesProgress(mode.pass);
        aPassWithNothingWaitingRunsToTheEnd(mode.pass);
        treatmentsWaitForTheLiveReading(mode.pass, wakeAll | wakeTreatments);
        treatmentsWaitForTheLiveReading(mode.pass, wakeTreatments);
        treatmentsWaitForTheLiveReading(mode.pass, wakeNums);
        resendIsConsumedBetweenPasses(mode.pass);
        liveReadingsAfterAGapAreNotSentTwice(mode.pass, mode.often);
        liveReadingsAfterAGapAreNotSentTwice(mode.pass, mode.seldom);
        nonmonotonicSensorOrderingDoesNotSkipLowerSlot(mode.pass);
        explicitResendReconsidersLowerSlotAfterNonmonotonicOrder(mode.pass);
        reactivatedOrLateHistoryLowerSlotIsReconsidered(mode.pass);
        completedSensorCursorPreservedAcrossPasses(mode.pass);
        nonmonotonicPollTimestampsWithinSingleSensor(mode.pass);
        staleRosterMetadataAfterRestartStillUploadsEligiblePolls(mode.pass);
    }
    aConflictingChunkGivesWayBetweenItsReadings();
    aConflictingChunkIsStillSentWhenNothingWaits();
    aRefusalWhileSendingOneByOneLeavesTheCursorAtTheReading();
    slotDecisionAndSweepRules();
    carriedWakes();
    numsOnlyWakeSendsTreatments();
    recentRanges();
    recentRangesAreBounded();
    std::puts("nightscout backlog: all tests passed");
    return 0;
}
