// Host tests for the Dexcom Clarity outbox and mapped storage (net/clarity).
// Built and run by tools/test-clarity-native.py; no Dexcom provider is needed.
#include "net/clarity/account_store.hpp"
#include "net/clarity/journal_snapshot.hpp"
#include "net/clarity/mapped.hpp"
#include "net/clarity/outbox.hpp"
#include <cassert>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <set>
#include <string>
#include <unistd.h>
#include <vector>

using namespace clarity;
namespace fs = std::filesystem;

namespace {
constexpr int64_t day = 86400, minute = 60;
constexpr int64_t base = 1'800'000'000; // 2027-01-15, a fixed "now" for every case
const std::string account = "11111111-2222-4333-8444-555555555555";
const std::string installation = "66666666-7777-4888-9999-aaaaaaaaaaaa";

fs::path scratch;
std::string fresh(const char *name) {
    auto dir = scratch / name;
    fs::remove_all(dir);
    fs::create_directories(dir);
    return (dir / "outbox.map").string();
}

void stream(std::vector<Reading> &out, const std::string &sensor, int64_t start, int wearDays,
            int64_t from, int64_t to, int mgdl = 120) {
    for (int64_t t = from; t <= to; t += 5 * minute)
        out.push_back({sensor, t, start, mgdl, 0.0, int(wearDays * day), 0, false});
}

// Prepares and acknowledges batches until nothing is left; returns every sent time.
std::set<int64_t> drain(Outbox &box, const Snapshot &s, int64_t since, int64_t now) {
    std::set<int64_t> sent;
    for (int batch = 0; batch < 1000 && box.prepare(s, since, now, false); ++batch) {
        for (auto t : box.pending().times) sent.insert(t);
        char receipt[37];
        std::snprintf(receipt, sizeof receipt, "00000000-0000-4000-8000-%012d", batch);
        box.acknowledge(receipt);
    }
    return sent;
}

Snapshot snapshotOf(std::vector<Reading> readings) {
    std::sort(readings.begin(), readings.end(), [](const Reading &a, const Reading &b) {
        return a.time != b.time ? a.time < b.time : a.sensor < b.sensor;
    });
    Snapshot s;
    s.readings = std::move(readings);
    return s;
}

// A 10-day G7 started during a 15-day Libre's life takes over from its first
// reading on, although the Libre's planned end (base + 7 d) is later than the
// G7's (base + 4 d).
void shorterReplacementTakesOver() {
    const int64_t libreStart = base - 8 * day, g7Start = base - 6 * day, g7First = g7Start + 30 * minute;
    std::vector<Reading> readings;
    stream(readings, "LIBRE3PLUS", libreStart, 15, libreStart + 60 * minute, base);
    stream(readings, "G7SENSOR", g7Start, 10, g7First + 150, base); // offset from Libre times
    Outbox box(fresh("replacement"), account, installation);
    const auto sent = drain(box, snapshotOf(readings), libreStart, base);
    size_t g7 = 0, libreAfter = 0;
    for (const auto &r : readings) {
        if (!sent.contains(r.time)) continue;
        if (r.sensor == "G7SENSOR") ++g7;
        else if (r.time > g7First + 5 * minute) ++libreAfter;
    }
    const size_t g7Total = std::count_if(readings.begin(), readings.end(),
                                         [](const Reading &r) { return r.sensor == "G7SENSOR"; });
    std::printf("replacement: G7 sent %zu/%zu, Libre after takeover %zu\n", g7, g7Total, libreAfter);
    assert(g7 + 1 >= g7Total && "the replacement's readings must be uploaded");
    assert(libreAfter == 0 && "the replaced sensor must not interleave after takeover");
}

// Backfill that arrives after a sensor was first seen is uploaded too.
void lateBackfillIsUploaded() {
    const int64_t start = base - 2 * day, now = base;
    const auto path = fresh("backfill");
    {
        std::vector<Reading> current;
        stream(current, "G7SENSOR", start, 10, now, now); // only the live reading so far
        Outbox box(path, account, installation);
        assert(drain(box, snapshotOf(current), start, now).size() == 1);
    }
    std::vector<Reading> all;
    stream(all, "G7SENSOR", start, 10, now - 6 * 60 * minute, now); // 6 h backfill arrives
    Outbox box(path, account, installation); // reopened, as after a restart
    const auto sent = drain(box, snapshotOf(all), start, now);
    std::printf("backfill: sent %zu of %zu older readings\n", sent.size(), all.size() - 1);
    assert(sent.size() == all.size() - 1 && "older backfill must not be skipped");
}

// GlucoseRecord values in a pending post: PublicDataContent is a wrapped,
// gzipped and base64-encoded list of entries whose Records are JSON text.
std::vector<int> uploadedGlucose(std::string_view body) {
    const auto post = Json::parse(body).at("DataPost");
    const auto wrapped = Json::parse(post.at("PublicDataContent").get<std::string>());
    const auto content = Json::parse(text(gunzip(unbase64(wrapped.at("Content").get<std::string>()))));
    std::vector<int> values;
    for (const auto &entry : content.at("Entries"))
        if (entry.at("RecordType") == "GlucoseRecord")
            for (const auto &record : Json::parse(entry.at("Records").get<std::string>()))
                values.push_back(record.at("Value").get<int>());
    return values;
}

// The upload value comes from Snapshot::exported, which is asked only about
// readings going into a batch: never for the whole history, never when up to date.
void exportedValueOnlyForSentReadings() {
    const int64_t start = base - 14 * day;
    std::vector<Reading> readings;
    for (int64_t t = start + 60 * minute; t <= base; t += minute) // a Libre 3 minute stream
        readings.push_back({"LIBRE3PLUS", t, start, 120, 0.0, int(15 * day), 0, false});
    auto s = snapshotOf(readings);
    size_t calls = 0;
    s.exported = [&](const Reading &r) { ++calls; return r.mgdl + 7; };
    Outbox box(fresh("exported"), account, installation);
    size_t sent = 0, batches = 0;
    for (; box.prepare(s, start, base, false); ++batches) {
        const auto values = uploadedGlucose(box.pendingBody());
        assert(values.size() == box.pending().times.size());
        for (int v : values) assert(v == 127 && "the exported value is uploaded, not the stored one");
        sent += box.pending().times.size();
        char receipt[37];
        std::snprintf(receipt, sizeof receipt, "00000000-0000-4000-8000-%012zu", batches);
        box.acknowledge(receipt);
    }
    std::printf("exported: %zu calls for %zu sent of %zu readings in %zu batches\n",
                calls, sent, readings.size(), batches);
    assert(calls == sent && "only readings in a batch are resolved");
    const auto before = calls;
    assert(!box.prepare(s, start, base, false));
    assert(calls == before && "an up-to-date scan resolves nothing");
}

// A calibrated value outside 20-600 is not sent at all: neither as itself nor
// as the stored value the app does not show. A long run of them (more than a
// whole batch) must not hold back the readings after it.
void unsupportedExportedValueIsSkipped() {
    const int64_t start = base - 3 * day, lowFrom = start + 2 * 60 * minute, lowTo = lowFrom + 2 * day;
    std::vector<Reading> readings;
    stream(readings, "G7SENSOR", start, 10, start + 60 * minute, base, 60);
    auto s = snapshotOf(readings);
    s.exported = [&](const Reading &r) { return r.time >= lowFrom && r.time <= lowTo ? 19 : r.mgdl + 7; };
    Outbox box(fresh("unsupported"), account, installation);
    std::set<int64_t> sent;
    for (int batch = 0; box.prepare(s, start, base, false); ++batch) {
        for (int v : uploadedGlucose(box.pendingBody())) assert(v == 67 && "only supported, calibrated values");
        for (auto t : box.pending().times) sent.insert(t);
        char receipt[37];
        std::snprintf(receipt, sizeof receipt, "00000000-0000-4000-8000-%012d", batch);
        box.acknowledge(receipt);
    }
    size_t low = 0, after = 0, afterTotal = 0;
    for (const auto &r : readings) {
        if (r.time >= lowFrom && r.time <= lowTo) low += sent.contains(r.time);
        else if (r.time > lowTo) { ++afterTotal; after += sent.contains(r.time); }
    }
    std::printf("unsupported: %zu low readings sent, %zu/%zu after them\n", low, after, afterTotal);
    assert(low == 0 && "an unsupported calibrated value is never uploaded");
    assert(after == afterTotal && "later readings are not starved");
}

struct Small { uint64_t value; };

// A creation interrupted before its first checkpoint was published reopens.
void interruptedCreationRecovers() {
    const auto dir = scratch / "interrupted";
    fs::remove_all(dir);
    fs::create_directories(dir);
    const auto grown = (dir / "grown.map").string();
    { std::ofstream(grown, std::ios::binary) << std::string(4096, '\0'); } // stopped after the first grow
    {
        MappedCheckpoint<Small> c(grown, "TESTCKP1", Small{7});
        assert(c.get().value == 7);
        c.save(Small{8});
    }
    {
        MappedCheckpoint<Small> c(grown, "TESTCKP1", Small{7});
        assert(c.get().value == 8 && "saved data must survive reopening");
    }
    // First checkpoint half written (body, no header): slot 1 still untouched.
    const auto half = (dir / "half.map").string();
    {
        std::string bytes(2 * 65536, '\0');
        bytes[sizeof(MappedHeader)] = 7;
        std::ofstream(half, std::ios::binary) << bytes;
    }
    {
        MappedCheckpoint<Small> c(half, "TESTCKP1", Small{9});
        assert(c.get().value == 9);
    }
    // The account store opens after the same interruption.
    const auto store = (dir / "account.map").string();
    { std::ofstream(store, std::ios::binary) << std::string(4096, '\0'); }
    assert(AccountStore(store).load().is_null());
    // Damage to a file that did save data still stops instead of resetting it.
    const auto damaged = (dir / "damaged.map").string();
    {
        MappedCheckpoint<Small> c(damaged, "TESTCKP1", Small{1});
        c.save(Small{2}); // writes slot 1
    }
    {
        std::fstream f(damaged, std::ios::binary | std::ios::in | std::ios::out);
        f.seekp(0); f.write("XXXXXXXX", 8);
        f.seekp(65536); f.write("XXXXXXXX", 8);
    }
    bool refused = false;
    try { MappedCheckpoint<Small> c(damaged, "TESTCKP1", Small{1}); }
    catch (const Error &) { refused = true; }
    assert(refused && "a damaged file with saved data must not be reset");
    // Truncated files that saved data: never mistaken for an unfinished creation.
    // The last save is the 5th (slot 0), or the 2nd (slot 1) so that slot 0 still
    // holds generation 1 and only the truncation hides the later save.
    auto truncatedRefused = [&](const char *name, int saves, size_t length) {
        const auto path = (dir / name).string();
        {
            MappedCheckpoint<Small> c(path, "TESTCKP1", Small{1});
            for (int i = 2; i <= saves; ++i) c.save(Small{uint64_t(i)});
        }
        fs::resize_file(path, length);
        bool stopped = false;
        try { MappedCheckpoint<Small> c(path, "TESTCKP1", Small{1}); }
        catch (const Error &) { stopped = true; }
        return stopped;
    };
    assert(truncatedRefused("t128.map", 5, 128) && "128-byte truncation must not reset saved state");
    assert(truncatedRefused("t4096.map", 2, 4096) && "4096-byte truncation must not reset saved state");
    assert(truncatedRefused("tslot.map", 2, 65536) && "one-slot truncation must not reset saved state");
    std::printf("interrupted creation: recovered; damaged or truncated saved data refused\n");
}

// selectReadings follows the same rules as the outbox.
void selectReadingsMatchesOutbox() {
    const int64_t libreStart = base - 8 * day, g7Start = base - 6 * day;
    std::vector<Reading> readings;
    stream(readings, "LIBRE3PLUS", libreStart, 15, libreStart + 60 * minute, base);
    stream(readings, "G7SENSOR", g7Start, 10, g7Start + 30 * minute + 150, base);
    const auto s = snapshotOf(readings);
    const auto picked = selectReadings(s.readings, {}, base - day, base, 100000);
    assert(!picked.empty());
    for (const auto &r : picked) assert(r.sensor == "G7SENSOR");
    // A source known earlier than its readings (backfill) moves the boundary back.
    std::vector<Reading> late;
    stream(late, "G7SENSOR", g7Start, 10, base - 60 * minute, base);
    const auto moved = selectReadings(snapshotOf(late).readings, {}, g7Start, base, 100000,
                                      {{"G7SENSOR", g7Start, g7Start + 10 * day, base}});
    assert(moved.size() == late.size());
    std::printf("selectReadings: activation order and earliest first\n");
}

// Saved acknowledged and pending glucose counts must be readable without
// creating an outbox file or needing uploads to be enabled first.
void savedProgressReadsWithoutMutating() {
    const auto path = fresh("saved-progress");
    const auto missing = Outbox::savedProgress(path, account, installation);
    assert(missing.acknowledged.count == 0 && missing.pending.count == 0);
    assert(!fs::exists(path));

    const int64_t start = base - 2 * day;
    std::vector<Reading> readings;
    stream(readings, "G7PROGRESS", start, 10, start + 10 * minute, start + 265 * 5 * minute);
    const auto snap = snapshotOf(readings);
    {
        Outbox box(path, account, installation);
        assert(box.prepare(snap, start, base, false));
        const auto firstBatch = box.pending().times;
        assert(firstBatch.size() == 256);
        box.acknowledge("00000000-0000-4000-8000-000000000001");
        assert(box.prepare(snap, start, base, false));
        const auto secondBatch = box.pending().times;
        assert(secondBatch.size() > 0);
        // Must also work non-exclusively while Outbox is still open.
        const auto live = Outbox::savedProgress(path, account, installation);
        assert(live.acknowledged.count == 256);
        assert(live.acknowledged.first == firstBatch.front());
        assert(live.acknowledged.last == firstBatch.back());
        assert(live.pending.count == static_cast<int64_t>(secondBatch.size()));
        assert(live.pending.first == secondBatch.front());
        assert(live.pending.last == secondBatch.back());
    }
    const auto reopened = Outbox::savedProgress(path, account, installation);
    assert(reopened.acknowledged.count == 256);
    assert(reopened.pending.count > 0);

    bool mismatched = false;
    try {
        (void)Outbox::savedProgress(path, "99999999-2222-4333-8444-555555555555", installation);
    } catch (const Error &) {
        mismatched = true;
    }
    assert(mismatched);
    std::printf("savedProgress: acknowledged=%lld pending=%lld (non-mutating)\n",
                (long long)reopened.acknowledged.count, (long long)reopened.pending.count);
}

// Decodes the compressed UserEventRecord array from the Dexcom DataPost wire payload.
Json decodeUserEvents(std::string_view wireBody) {
    const auto envelope = Json::parse(wireBody.begin(), wireBody.end());
    const auto wrapped = Json::parse(envelope.at("DataPost").at("PublicDataContent").get<std::string>());
    const auto plain = text(gunzip(unbase64(wrapped.at("Content").get<std::string>())));
    const auto content = Json::parse(plain);
    for (const auto &entry : content.at("Entries")) {
        if (entry.at("RecordType") == "UserEventRecord")
            return Json::parse(entry.at("Records").get<std::string>());
    }
    return Json::array();
}

// Room Journal JSON snapshots drive create, edit, delete, since-window,
// recoveryId stability, zero-correction deletion, unavailable-source protection,
// and disabling journal uploads while a batch with events is pending.
void journalSnapshotLifecycle() {
    const auto path = fresh("journal-events");
    Outbox box(path, account, installation);
    const int64_t since = base - 2 * day;
    const int64_t t1 = base - 3600, t2 = base - 3000, t3 = base - 2400, t4 = base - 1800, t5 = base - 1200;
    const std::string k1 = "r:10000000000000000000000000000001";
    const std::string k2 = "r:10000000000000000000000000000002";
    const std::string k3 = "r:10000000000000000000000000000003";
    const std::string k4 = "r:10000000000000000000000000000004";
    const std::string k5 = "r:10000000000000000000000000000005";

    // 1. Create carbs, rapid insulin, long insulin, fingerstick BG and a text-only UTF-8 note.
    const std::string initialJson =
        R"({"keys":[")" + k1 + R"(",")" + k2 + R"(",")" + k3 + R"(",")" + k4 + R"(",")" + k5 + R"("],"events":[)"
        R"({"key":")" + k1 + R"(","time":)" + std::to_string(t1) + R"(,"kind":3,"value":45,"label":"Lunch","textOnly":false},)"
        R"({"key":")" + k2 + R"(","time":)" + std::to_string(t2) + R"(,"kind":1,"value":4.5,"label":"NovoRapid","textOnly":false},)"
        R"({"key":")" + k3 + R"(","time":)" + std::to_string(t3) + R"(,"kind":2,"value":12,"label":"Tresiba","textOnly":false},)"
        R"({"key":")" + k4 + R"(","time":)" + std::to_string(t4) + R"(,"kind":5,"value":112,"label":"Meter","textOnly":false},)"
        R"({"key":")" + k5 + R"(","time":)" + std::to_string(t5) + R"(,"kind":4,"value":0,"label":"Caf\u00e9 walk \ud83d\udeb6","textOnly":true})"
        R"(]})";
    Snapshot s1;
    assert(parseJournalSnapshot(initialJson, since, s1));
    assert(s1.numbers.size() == 5);
    assert(s1.numberInventories.size() == 1);
    assert(box.prepare(s1, since, base, true));
    const auto events1 = decodeUserEvents(box.pendingBody());
    assert(events1.size() == 5);
    std::string carbEventId;
    bool sawCarbs = false, sawRapid = false, sawLong = false, sawBg = false, sawNote = false;
    for (const auto &ev : events1) {
        assert(ev.at("RecordStatus") == "New");
        const auto name = ev.at("Name").get<std::string>();
        if (name == "Carbs") {
            assert(ev.at("Units") == "grams" && ev.at("Value") == "45");
            carbEventId = ev.at("EventId").get<std::string>();
            sawCarbs = true;
        } else if (name == "Insulin" && ev.at("SubType") == "Fast-Acting") {
            assert(ev.at("Value") == "450" && ev.at("ValueDescription") == "NovoRapid 4.5");
            sawRapid = true;
        } else if (name == "Insulin" && ev.at("SubType") == "Long-Acting") {
            assert(ev.at("Value") == "1200" && ev.at("ValueDescription") == "Tresiba 12");
            sawLong = true;
        } else if (name == "BG") {
            assert(ev.at("Units") == "mgdl" && ev.at("Value") == "112");
            assert(ev.at("ValueDescription") == "Meter 112 mg/dL");
            sawBg = true;
        } else if (name == "Note") {
            assert(ev.at("Value") == "Caf\xC3\xA9 walk \xF0\x9F\x9A\xB6");
            sawNote = true;
        }
    }
    assert(sawCarbs && sawRapid && sawLong && sawBg && sawNote && !carbEventId.empty());
    box.acknowledge("00000000-0000-4000-8000-000000000010");

    // 2. Unchanged snapshot produces no new upload.
    assert(!box.prepare(s1, since, base, true));

    // 3. Moving `since` forward past t1 while k1 stays in `keys` (stable recoveryId
    //    even after FULL_HISTORY recovery reassigns local Room IDs) must NOT delete k1.
    const std::string newerSinceJson =
        R"({"keys":[")" + k1 + R"(",")" + k2 + R"(",")" + k3 + R"(",")" + k4 + R"(",")" + k5 + R"("],"events":[)"
        R"({"key":")" + k2 + R"(","time":)" + std::to_string(t2) + R"(,"kind":1,"value":4.5,"label":"NovoRapid","textOnly":false},)"
        R"({"key":")" + k3 + R"(","time":)" + std::to_string(t3) + R"(,"kind":2,"value":12,"label":"Tresiba","textOnly":false},)"
        R"({"key":")" + k4 + R"(","time":)" + std::to_string(t4) + R"(,"kind":5,"value":112,"label":"Meter","textOnly":false},)"
        R"({"key":")" + k5 + R"(","time":)" + std::to_string(t5) + R"(,"kind":4,"value":0,"label":"Caf\u00e9 walk \ud83d\udeb6","textOnly":true})"
        R"(]})";
    Snapshot sSince;
    assert(parseJournalSnapshot(newerSinceJson, t2, sSince));
    assert(!box.prepare(sSince, t2, base, true));

    // 4. Absent or malformed journal snapshot (no inventory added) must NOT delete anything.
    Snapshot sMalformed;
    assert(!parseJournalSnapshot("{broken", since, sMalformed));
    assert(!parseJournalSnapshot(R"({"keys":["bad/slash"],"events":[]})", since, sMalformed));
    assert(!parseJournalSnapshot(R"({"keys":[123],"events":[]})", since, sMalformed));
    assert(sMalformed.numberInventories.empty());
    assert(!box.prepare(sMalformed, since, base, true));

    // 5. Editing an entry sends RecordStatus=Updated with the same EventId.
    const std::string editedJson =
        R"({"keys":[")" + k1 + R"(",")" + k2 + R"(",")" + k3 + R"(",")" + k4 + R"(",")" + k5 + R"("],"events":[)"
        R"({"key":")" + k1 + R"(","time":)" + std::to_string(t1) + R"(,"kind":3,"value":60,"label":"Lunch","textOnly":false},)"
        R"({"key":")" + k2 + R"(","time":)" + std::to_string(t2) + R"(,"kind":1,"value":4.5,"label":"NovoRapid","textOnly":false},)"
        R"({"key":")" + k3 + R"(","time":)" + std::to_string(t3) + R"(,"kind":2,"value":12,"label":"Tresiba","textOnly":false},)"
        R"({"key":")" + k4 + R"(","time":)" + std::to_string(t4) + R"(,"kind":5,"value":112,"label":"Meter","textOnly":false},)"
        R"({"key":")" + k5 + R"(","time":)" + std::to_string(t5) + R"(,"kind":4,"value":0,"label":"Caf\u00e9 walk \ud83d\udeb6","textOnly":true})"
        R"(]})";
    Snapshot sEdited;
    assert(parseJournalSnapshot(editedJson, since, sEdited));
    assert(box.prepare(sEdited, since, base, true));
    const auto eventsEdited = decodeUserEvents(box.pendingBody());
    assert(eventsEdited.size() == 1);
    assert(eventsEdited[0].at("RecordStatus") == "Updated");
    assert(eventsEdited[0].at("EventId") == carbEventId);
    assert(eventsEdited[0].at("Value") == "60");
    box.acknowledge("00000000-0000-4000-8000-000000000011");

    // 6. Deleting k1 (or correcting it to 0 so ClarityJournalTransfer omits it from `keys`)
    //    emits RecordStatus=Deleted for the same EventId.
    const std::string deletedOneJson =
        R"({"keys":[")" + k2 + R"(",")" + k3 + R"(",")" + k4 + R"(",")" + k5 + R"("],"events":[)"
        R"({"key":")" + k2 + R"(","time":)" + std::to_string(t2) + R"(,"kind":1,"value":4.5,"label":"NovoRapid","textOnly":false},)"
        R"({"key":")" + k3 + R"(","time":)" + std::to_string(t3) + R"(,"kind":2,"value":12,"label":"Tresiba","textOnly":false},)"
        R"({"key":")" + k4 + R"(","time":)" + std::to_string(t4) + R"(,"kind":5,"value":112,"label":"Meter","textOnly":false},)"
        R"({"key":")" + k5 + R"(","time":)" + std::to_string(t5) + R"(,"kind":4,"value":0,"label":"Caf\u00e9 walk \ud83d\udeb6","textOnly":true})"
        R"(]})";
    Snapshot sDeletedOne;
    assert(parseJournalSnapshot(deletedOneJson, since, sDeletedOne));
    assert(box.prepare(sDeletedOne, since, base, true));
    const auto eventsDel = decodeUserEvents(box.pendingBody());
    assert(eventsDel.size() == 1);
    assert(eventsDel[0].at("RecordStatus") == "Deleted");
    assert(eventsDel[0].at("EventId") == carbEventId);
    box.acknowledge("00000000-0000-4000-8000-000000000012");

    // 7. Disabling journal uploads (`sendNumbers = false`) while a mixed glucose+journal
    //    batch is pending must NOT retry the disabled journal events, must allow glucose
    //    uploads to continue in a glucose-only batch, and must retain the possibly-sent
    //    EventId as unconfirmed so BOTH keeping (re-sends New) and deleting/zeroing while
    //    disabled (emits Deleted for that EventId) work cleanly on re-enable.
    const int64_t sensorStart = base - 2 * day;
    std::vector<Reading> readings;
    stream(readings, "G7MIXED", sensorStart, 10, base - 15 * minute, base);
    Snapshot sMixed = snapshotOf(readings);
    const std::string k6 = "r:10000000000000000000000000000006";
    const std::string k7 = "r:10000000000000000000000000000007";
    const std::string mixedJournalJson =
        R"({"keys":[")" + k2 + R"(",")" + k3 + R"(",")" + k4 + R"(",")" + k5 + R"(",")" + k6 + R"(",")" + k7 + R"("],"events":[)"
        R"({"key":")" + k2 + R"(","time":)" + std::to_string(t2) + R"(,"kind":1,"value":4.5,"label":"NovoRapid","textOnly":false},)"
        R"({"key":")" + k3 + R"(","time":)" + std::to_string(t3) + R"(,"kind":2,"value":12,"label":"Tresiba","textOnly":false},)"
        R"({"key":")" + k4 + R"(","time":)" + std::to_string(t4) + R"(,"kind":5,"value":112,"label":"Meter","textOnly":false},)"
        R"({"key":")" + k5 + R"(","time":)" + std::to_string(t5) + R"(,"kind":4,"value":0,"label":"Caf\u00e9 walk \ud83d\udeb6","textOnly":true},)"
        R"({"key":")" + k6 + R"(","time":)" + std::to_string(base - 600) + R"(,"kind":3,"value":25,"label":"Snack","textOnly":false},)"
        R"({"key":")" + k7 + R"(","time":)" + std::to_string(base - 300) + R"(,"kind":1,"value":3,"label":"NovoRapid","textOnly":false})"
        R"(]})";
    assert(parseJournalSnapshot(mixedJournalJson, since, sMixed));
    assert(box.prepare(sMixed, since, base, true));
    assert(box.pending().times.size() == readings.size());
    assert(box.pending().events.size() == 2);
    const auto pendingEventsBeforeDisable = decodeUserEvents(box.pendingBody());
    std::string k6EventId, k7EventId;
    for (const auto &ev : pendingEventsBeforeDisable) {
        if (ev.at("Name") == "Carbs") k6EventId = ev.at("EventId").get<std::string>();
        if (ev.at("Name") == "Insulin") k7EventId = ev.at("EventId").get<std::string>();
    }
    assert(!k6EventId.empty() && !k7EventId.empty());
    // Simulate lost reply followed by user disabling journal uploads (`sendNumbers = false`).
    Snapshot sGlucoseOnly = snapshotOf(readings);
    assert(box.prepare(sGlucoseOnly, since, base, false));
    assert(box.pending().times.size() == readings.size());
    assert(box.pending().events.empty());
    assert(decodeUserEvents(box.pendingBody()).empty());
    box.acknowledge("00000000-0000-4000-8000-000000000013");
    // While disabled, user deletes/zeros k7 (3 U dose) while keeping k6 (25 g snack).
    // Re-enabling journal uploads must emit Deleted for k7's exact EventId AND re-send
    // New for k6's exact EventId.
    const std::string afterDisableJson =
        R"({"keys":[")" + k2 + R"(",")" + k3 + R"(",")" + k4 + R"(",")" + k5 + R"(",")" + k6 + R"("],"events":[)"
        R"({"key":")" + k2 + R"(","time":)" + std::to_string(t2) + R"(,"kind":1,"value":4.5,"label":"NovoRapid","textOnly":false},)"
        R"({"key":")" + k3 + R"(","time":)" + std::to_string(t3) + R"(,"kind":2,"value":12,"label":"Tresiba","textOnly":false},)"
        R"({"key":")" + k4 + R"(","time":)" + std::to_string(t4) + R"(,"kind":5,"value":112,"label":"Meter","textOnly":false},)"
        R"({"key":")" + k5 + R"(","time":)" + std::to_string(t5) + R"(,"kind":4,"value":0,"label":"Caf\u00e9 walk \ud83d\udeb6","textOnly":true},)"
        R"({"key":")" + k6 + R"(","time":)" + std::to_string(base - 600) + R"(,"kind":3,"value":25,"label":"Snack","textOnly":false})"
        R"(]})";
    Snapshot sAfterDisable = snapshotOf(readings);
    assert(parseJournalSnapshot(afterDisableJson, since, sAfterDisable));
    assert(box.prepare(sAfterDisable, since, base, true));
    assert(box.pending().times.empty());
    const auto eventsReenabled = decodeUserEvents(box.pendingBody());
    assert(eventsReenabled.size() == 2);
    bool sawK6New = false, sawK7Deleted = false;
    for (const auto &ev : eventsReenabled) {
        if (ev.at("EventId") == k6EventId && ev.at("RecordStatus") == "New" && ev.at("Value") == "25")
            sawK6New = true;
        if (ev.at("EventId") == k7EventId && ev.at("RecordStatus") == "Deleted")
            sawK7Deleted = true;
    }
    assert(sawK6New && sawK7Deleted);
    box.acknowledge("00000000-0000-4000-8000-000000000014");
    assert(!box.prepare(sAfterDisable, since, base, true));

    // 8. An empty valid journal deletes all remaining 5 uploaded events.
    Snapshot sEmpty;
    assert(parseJournalSnapshot(R"({"keys":[],"events":[]})", since, sEmpty));
    assert(box.prepare(sEmpty, since, base, true));
    const auto eventsEmpty = decodeUserEvents(box.pendingBody());
    assert(eventsEmpty.size() == 5);
    for (const auto &ev : eventsEmpty) assert(ev.at("RecordStatus") == "Deleted");
    box.acknowledge("00000000-0000-4000-8000-000000000015");
    assert(!box.prepare(sEmpty, since, base, true));
    std::printf("journalSnapshot: recoveryId, update, zero-delete, unconfirmed-disable-delete, malformed-protection\n");
}
} // namespace

int main() {
    scratch = fs::temp_directory_path() / ("clarity-native-" + std::to_string(::getpid()));
    fs::create_directories(scratch);
    shorterReplacementTakesOver();
    lateBackfillIsUploaded();
    exportedValueOnlyForSentReadings();
    unsupportedExportedValueIsSkipped();
    interruptedCreationRecovers();
    selectReadingsMatchesOutbox();
    savedProgressReadsWithoutMutating();
    journalSnapshotLifecycle();
    fs::remove_all(scratch);
    std::puts("PASS: Clarity outbox and mapped storage");
}
