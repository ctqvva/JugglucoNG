#pragma once
#include <string_view>
#include <initializer_list>
#include "libjuice/include/juice/juice.h"

// Wire tracing is a developer build opt-in; never override NOLOG or change
// libjuice’s process-wide log level while an agent is being destroyed.
#if defined(NOLOG)
inline constexpr auto iceJuiceLogLevel = JUICE_LOG_LEVEL_NONE;
#elif defined(JUGGLUCO_ICE_WIRE_TRACE)
inline constexpr auto iceJuiceLogLevel = JUICE_LOG_LEVEL_VERBOSE;
#else
inline constexpr auto iceJuiceLogLevel = JUICE_LOG_LEVEL_WARN;
#endif

#if defined(JUGGLUCO_ICE_WIRE_TRACE) && !defined(NOLOG)
#define LOGGERICEWIRE(...) LOGGER("ICE wire: " __VA_ARGS__)
#else
#define LOGGERICEWIRE(...) ((void)0)
#endif

inline bool iceLogContainsPrivateDetails(std::string_view message) {
    for(const std::string_view marker:{"Got username:","Got nonce:","Got realm:","username=\"",
                                      "password=\"","ufrag=\"","pwd=\"","username \"",
                                      "a=ice-pwd:","a=ice-ufrag:","ufrag check failed, expected=",
                                      "a=candidate:","Failed to parse candidate:",
                                      "Failed to parse remote SDP candidate:"})
        if(message.find(marker)!=std::string_view::npos) return true;
    return false;
}
