// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "outbox.hpp"
#include <cmath>
#include <cstdint>
#include <iterator>
#include <limits>
#include <string>
#include <string_view>
#include <vector>

namespace clarity {

inline std::string journalEventKey(int64_t id) {
    return "journal/" + std::to_string(id) + "/0/0";
}

// Parses the ASCII JSON snapshot exported by ClarityJournalTransfer.
// Returns true and appends to `out.numbers` + `out.numberInventories` only when
// the full inventory (`ids`) parsed cleanly, so malformed or partial payloads
// never trigger false deletions in Dexcom Clarity.
inline bool parseJournalSnapshot(std::string_view jsonText, int64_t since, Snapshot &out) {
    if (jsonText.empty())
        return false;
    Json root;
    try {
        root = Json::parse(jsonText.begin(), jsonText.end());
    } catch (...) {
        diagnostic("error: Clarity journal snapshot is not valid JSON");
        return false;
    }
    if (!root.is_object())
        return false;
    const auto idsIt = root.find("ids");
    const auto eventsIt = root.find("events");
    if (idsIt == root.end() || !idsIt->is_array() ||
        eventsIt == root.end() || !eventsIt->is_array())
        return false;

    auto readPositiveInt64 = [](const Json &v, int64_t &result) -> bool {
        if (!v.is_number_integer())
            return false;
        if (v.is_number_unsigned()) {
            const auto u = v.get<uint64_t>();
            if (u == 0 || u > static_cast<uint64_t>(std::numeric_limits<int64_t>::max()))
                return false;
            result = static_cast<int64_t>(u);
            return true;
        }
        const auto s = v.get<int64_t>();
        if (s <= 0)
            return false;
        result = s;
        return true;
    };

    NumberInventory inventory{"journal", 0, 0};
    for (const auto &entry : *idsIt) {
        int64_t id = 0;
        if (!readPositiveInt64(entry, id))
            return false;
        inventory.keys.insert(journalEventKey(id));
    }

    std::vector<Number> parsed;
    parsed.reserve(eventsIt->size());
    for (const auto &item : *eventsIt) {
        if (!item.is_object())
            continue;
        const auto idIt = item.find("id");
        const auto timeIt = item.find("time");
        const auto kindIt = item.find("kind");
        const auto valueIt = item.find("value");
        const auto labelIt = item.find("label");
        if (idIt == item.end() || timeIt == item.end() ||
            kindIt == item.end() || !kindIt->is_number_integer() ||
            valueIt == item.end() || !valueIt->is_number() ||
            labelIt == item.end() || !labelIt->is_string())
            continue;
        int64_t id = 0;
        int64_t eventTime = 0;
        if (!readPositiveInt64(*idIt, id) || !readPositiveInt64(*timeIt, eventTime))
            continue;
        const int64_t kindVal = kindIt->is_number_unsigned()
            ? (kindIt->get<uint64_t>() <= 5 ? static_cast<int64_t>(kindIt->get<uint64_t>()) : -1)
            : kindIt->get<int64_t>();
        if (kindVal < static_cast<int64_t>(NumberKind::Rapid) ||
            kindVal > static_cast<int64_t>(NumberKind::Blood))
            continue;
        const auto kind = static_cast<NumberKind>(kindVal);
        const double value = valueIt->get<double>();
        if (!std::isfinite(value))
            continue;
        const std::string label = labelIt->get<std::string>();
        const bool textOnly = item.contains("textOnly") && item["textOnly"].is_boolean() &&
                              item["textOnly"].get<bool>();
        if ((kind == NumberKind::Rapid || kind == NumberKind::Long ||
             kind == NumberKind::Carbs || kind == NumberKind::Blood) && value <= 0)
            continue;
        if (kind == NumberKind::Note && textOnly && label.empty())
            continue;
        auto key = journalEventKey(id);
        inventory.keys.insert(key);
        if (eventTime < since)
            continue;
        parsed.push_back({std::move(key), label, eventTime, value, kind, 1.0, false, textOnly});
    }

    out.numbers.insert(out.numbers.end(),
                       std::make_move_iterator(parsed.begin()),
                       std::make_move_iterator(parsed.end()));
    out.numberInventories.push_back(std::move(inventory));
    return true;
}

} // namespace clarity
