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

inline bool isValidJournalKeyToken(std::string_view token) {
    if (token.empty() || token.size() > 64)
        return false;
    for (unsigned char c : token) {
        const bool ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') ||
                        (c >= 'A' && c <= 'Z') || c == ':' || c == '-' || c == '_';
        if (!ok)
            return false;
    }
    return true;
}

inline std::string journalEventKey(std::string_view token) {
    return "journal/" + std::string(token);
}

// Parses the ASCII JSON snapshot exported by ClarityJournalTransfer.
// Returns true and appends to `out.numbers` + `out.numberInventories` only when
// the full retained key inventory (`keys`) parsed cleanly, so malformed or
// partial payloads never trigger false deletions in Dexcom Clarity.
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
    const auto keysIt = root.find("keys");
    const auto eventsIt = root.find("events");
    if (keysIt == root.end() || !keysIt->is_array() ||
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
    inventory.opaqueKeys = true;
    for (const auto &entry : *keysIt) {
        if (!entry.is_string())
            return false;
        const auto token = entry.get<std::string>();
        if (!isValidJournalKeyToken(token))
            return false;
        inventory.keys.insert(journalEventKey(token));
    }

    std::vector<Number> parsed;
    parsed.reserve(eventsIt->size());
    for (const auto &item : *eventsIt) {
        if (!item.is_object())
            continue;
        const auto keyIt = item.find("key");
        const auto timeIt = item.find("time");
        const auto kindIt = item.find("kind");
        const auto valueIt = item.find("value");
        const auto labelIt = item.find("label");
        if (keyIt == item.end() || !keyIt->is_string() ||
            timeIt == item.end() ||
            kindIt == item.end() || !kindIt->is_number_integer() ||
            valueIt == item.end() || !valueIt->is_number() ||
            labelIt == item.end() || !labelIt->is_string())
            continue;
        const auto token = keyIt->get<std::string>();
        int64_t eventTime = 0;
        if (!isValidJournalKeyToken(token) || !readPositiveInt64(*timeIt, eventTime))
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
        auto key = journalEventKey(token);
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
