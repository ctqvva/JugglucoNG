#pragma once

#include <array>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string_view>
#include <utility>

#include "libjuice/include/juice/juice.h"

class LocalICESignalSession {
public:
    LocalICESignalSession(int allindex, juice_agent_t *agent,
                          uint64_t agentGeneration, std::string_view label,
                          bool side, const std::array<uint8_t, 16> &key,
                          std::string_view localGeneration);
    ~LocalICESignalSession();

    LocalICESignalSession(const LocalICESignalSession &) = delete;
    LocalICESignalSession &operator=(const LocalICESignalSession &) = delete;

    bool start();
    void stop();
    void publishDescription(std::string_view description);
    void setAcceptedRemoteDescription(std::string_view description);
    void publishCandidate(std::string_view candidate);
    void publishGatheringDone();
    // remoteAddress: the peer side of the selected ICE pair ("ip:port"), empty
    // while not known yet, anything else when no direct IPv4 route exists.
    void markConnected(std::string_view remoteAddress = {});
    bool requestPromotionProbe();
    bool hasAuthenticatedPeer() const;

private:
    struct Impl;
    std::unique_ptr<Impl> impl;
};

std::shared_ptr<LocalICESignalSession> startLocalICESignal(
    int allindex, juice_agent_t *agent, uint64_t agentGeneration,
    std::string_view label, bool side, const std::array<uint8_t, 16> &key,
    std::string_view localGeneration);

// Owns the active LAN discovery session slot and serializes stop/join across
// concurrent teardown callers (e.g. endConnection() vs failed initAgent()).
// Lock order: lifecycleMutex, then slotMutex. current() only locks slotMutex
// so callbacks running on the discovery thread cannot deadlock against stop().
template<class Session = LocalICESignalSession>
class LocalICESignalSlot {
public:
    std::shared_ptr<Session> current() {
        std::lock_guard<std::mutex> lock(slotMutex);
        return session;
    }

    void replace(std::shared_ptr<Session> replacement) {
        std::lock_guard<std::mutex> lifecycleLock(lifecycleMutex);
        std::shared_ptr<Session> previous;
        {
            std::lock_guard<std::mutex> lock(slotMutex);
            previous = std::exchange(session, std::move(replacement));
        }
        if (previous)
            previous->stop();
    }

    void cancel() { replace(nullptr); }

private:
    std::mutex lifecycleMutex;
    std::mutex slotMutex;
    std::shared_ptr<Session> session;
};
